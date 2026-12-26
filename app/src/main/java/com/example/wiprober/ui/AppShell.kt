package com.example.wiprober.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.wiprober.WifiRadioModel
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.engine.ai.*
import com.example.wiprober.engine.network.NetToolsEngine
import com.example.wiprober.engine.integrations.UnifiApEnrichment
import com.example.wiprober.engine.network.DiscoveredLanHost
import com.example.wiprober.mapper.engine.*
import com.example.wiprober.mapper.engine.radio.BleAvailability
import com.example.wiprober.mapper.ui.SettingsUiState
import com.example.wiprober.ui.components.SpectrumChannelView
import com.example.wiprober.ui.features.ai.*
import com.example.wiprober.ui.features.analyzer.*
import com.example.wiprober.ui.features.dashboard.StatusDashboardScreen
import com.example.wiprober.ui.features.dashboard.StatusDashboardUiState
import com.example.wiprober.ui.features.discovery.DiscoveryUiState
import com.example.wiprober.ui.features.discovery.Topology3DCanvas
import com.example.wiprober.ui.features.guard.NetworkGuardScreen
import com.example.wiprober.ui.features.privacy.PrivacyShieldScreen
import com.example.wiprober.ui.features.mapper.*
import com.example.wiprober.ui.features.projects.EsxProjectsScreen
import com.example.wiprober.ui.features.projects.EsxProjectsUiState
import com.example.wiprober.ui.features.projects.PendingNewProjectPlan
import com.example.wiprober.ui.features.settings.PingLynxSettingsScreen
import com.example.wiprober.ui.features.settings.PingLynxSpeedtestSheet
import kotlinx.coroutines.launch
import com.example.wiprober.ui.features.tools.ToolRoute
import com.example.wiprober.ui.features.tools.ToolRouteHost
import com.example.wiprober.ui.features.tools.ToolsHubScreen
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import com.example.wiprober.ui.theme.RfColorRamp
import java.util.Locale

sealed interface PingLynxRoute {
    data object Statut : PingLynxRoute
    data object Reseau : PingLynxRoute
    data object Mapper : PingLynxRoute
    data object Outils : PingLynxRoute
    data object EsxProjects : PingLynxRoute
    data object Settings : PingLynxRoute
    data object PrivacyShield : PingLynxRoute
    data object SmartDiagnose : PingLynxRoute
    data object PingLynxAi : PingLynxRoute
    data class Tool(val toolRoute: ToolRoute) : PingLynxRoute
}

enum class AppTab(val label: String, val icon: ImageVector, val route: PingLynxRoute) {
    STATUT("Statut", Icons.Rounded.Radar, PingLynxRoute.Statut),
    RESEAU("Réseau", Icons.Rounded.Hub, PingLynxRoute.Reseau),
    MAPPER("Mapper", Icons.Rounded.Map, PingLynxRoute.Mapper),
    OUTILS("Outils", Icons.Rounded.Build, PingLynxRoute.Outils)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PingLynxAppShell(
    statusState: StatusDashboardUiState,
    analyzerState: AnalyzerUiState,
    discoveryState: DiscoveryUiState,
    mapperState: MapperUiState,
    esxProjectsState: EsxProjectsUiState,
    pendingNewPlan: PendingNewProjectPlan?,
    settingsState: SettingsUiState,
    preflightReport: PreflightReport,
    preflightFeedback: String?,
    externalRoute: PingLynxRoute? = null,
    onConsumeExternalRoute: () -> Unit = {},
    onRefreshStatus: () -> Unit,
    onSetDashboardMode: (DashboardMode) -> Unit = {},
    onTogglePinQuickAction: (QuickActionId) -> Unit = {},
    onMoveQuickAction: (QuickActionId, Int) -> Unit = { _, _ -> },
    onRefreshPreflight: () -> Unit,
    onDisableThrottle: () -> Unit,
    onRequestPermissions: (Array<String>) -> Unit,
    onLaunchIntent: (Intent) -> Unit,
    onAnalyzerTab: (AnalyzerTab) -> Unit,
    onAnalyzerToggleBand: (RfBand) -> Unit,
    onAnalyzerSpectrumBand: (RfBand) -> Unit,
    onAnalyzerCycleSort: () -> Unit,
    onDiscoveryCidr: (String) -> Unit,
    onDiscoverySearch: (String) -> Unit,
    onDiscoveryTag: (String?) -> Unit,
    onDiscoveryScan: () -> Unit,
    onDiscoveryStop: () -> Unit,
    onDiscoverySelectHost: (DiscoveredLanHost?) -> Unit,
    onDiscoveryPortScan: (String) -> Unit,
    onDiscoveryPing: (String) -> Unit,
    onDiscoveryTrace: (String) -> Unit,
    onDiscoveryWol: (DiscoveredLanHost) -> Unit,
    onMapperStartOrResume: () -> Unit,
    onMapperPause: () -> Unit,
    onMapperStop: () -> Unit,
    onMapperBackdrop: (MapperBackdrop) -> Unit,
    onMapperCaptureGps: () -> Unit,
    onMapperAddManualGps: (Double, Double) -> Unit,
    onMapperClearGps: () -> Unit,
    onMapperImportPlan: () -> Unit,
    onMapperScale: (Double) -> Unit,
    onMapperRefreshSessions: () -> Unit,
    onMapperCompare: (String, String) -> Unit,
    onMapperCompareMode: (CompareMode) -> Unit,
    onMapperCloseCompare: () -> Unit,
    onMapperToggleFormat: (ExportFormat) -> Unit,
    onMapperPickSaf: () -> Unit,
    onMapperConfirmExport: () -> Unit,
    onMapperShareExport: () -> Unit,
    onMapperConsumeToast: () -> Unit,
    onEsxRefresh: () -> Unit,
    onEsxPickNewFloorplan: () -> Unit,
    onEsxConfirmCreateProject: (String, String) -> Unit,
    onEsxDismissCreateProject: () -> Unit,
    onEsxPickImport: () -> Unit,
    onEsxOpenMapper: (String) -> Unit,
    onEsxRequestExport: (String) -> Unit,
    onEsxConfirmUncalibratedExport: () -> Unit,
    onEsxDismissExportPreflight: () -> Unit,
    onEsxRename: (String, String) -> Unit,
    onEsxDelete: (String) -> Unit,
    onEsxDismissFeedback: () -> Unit,
    onSettingsSearch: (String) -> Unit,
    onSettingsToggleSection: (SettingsSection) -> Unit,
    onSettingsApplyPreset: (SettingsPreset) -> Unit,
    onSettingsUpdate: ((MapperSettings) -> MapperSettings) -> Unit,
    onSettingsResetSection: (SettingsSection) -> Unit,
    onSettingsResetAll: () -> Unit,
    onSettingsExportBackup: () -> Unit,
    onSettingsImportBackup: () -> Unit,
    onSettingsExportLogs: () -> Unit,
    unifiEnrichments: Map<String, UnifiApEnrichment> = emptyMap(),
    onConfirmBundleExport: ((ExportBundleSelection) -> Unit)? = null,
    onOpenPcapBridge: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestStatus by rememberUpdatedState(statusState)
    val diagEngine = remember { SmartDiagnoseEngine() }
    val netTools = remember { NetToolsEngine() }
    val aiKeyStore = remember(context) { AndroidKeystoreAiApiKeyStore(context) }
    val aiOrchestrator = remember(context) {
        val ds = DefaultAiTelemetryDataSource({ latestStatus.snapshot }, netTools, AppDatabase.getInstance(context))
        PingLynxAiOrchestrator(AiToolRegistry(ds, diagEngine), LlmProviderClient(aiKeyStore))
    }
    val aiViewModel = remember(context) {
        PingLynxAiViewModel(aiOrchestrator, AiChatHistoryStore(AppDatabase.getInstance(context)), settingsState.settings)
    }
    LaunchedEffect(settingsState.settings) { aiViewModel.syncSettings(settingsState.settings) }
    val aiUiState by aiViewModel.state.collectAsState()
    var smartDiagReport by remember { mutableStateOf<SmartDiagnoseReport?>(null) }
    var smartDiagRunning by remember { mutableStateOf(false) }
    val runSmartDiagnoseAction: () -> Unit = {
        if (!smartDiagRunning) {
            smartDiagRunning = true
            scope.launch {
                smartDiagReport = diagEngine.runLive(latestStatus.snapshot, netTools)
                smartDiagRunning = false
            }
        }
    }

    var currentRoute by remember { mutableStateOf<PingLynxRoute>(PingLynxRoute.Statut) }
    var lastTab by remember { mutableStateOf(AppTab.STATUT) }
    var reseauSubTab by remember { mutableStateOf(ReseauSubTab.ANALYZER) }
    var showPreflight by remember { mutableStateOf(false) }
    var showSpeedtest by remember { mutableStateOf(false) }
    var showExportBundle by remember { mutableStateOf(false) }

    val askAiFromDiagnose: (SmartDiagnoseReport?) -> Unit = { rep ->
        currentRoute = PingLynxRoute.PingLynxAi
        val prompt = rep?.let { "Analyser ce diagnostic (${it.story.headline}) et prioriser les actions." }
            ?: "Diagnostic complet du réseau et notes d'usage"
        aiViewModel.sendQuery(prompt)
    }
    val exportSmartDiagMd: (String) -> Unit = { md ->
        val share = Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply { type = "text/markdown"; putExtra(Intent.EXTRA_TEXT, md) },
            "Exporter Smart Diagnose (.md)"
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(share) }
    }

    LaunchedEffect(externalRoute) {
        if (externalRoute != null) {
            currentRoute = externalRoute
            AppTab.entries.firstOrNull { it.route == externalRoute }?.let { lastTab = it }
            onConsumeExternalRoute()
        }
    }

    val isFullScreenOverlay = when (currentRoute) {
        PingLynxRoute.Statut, PingLynxRoute.Reseau, PingLynxRoute.Mapper, PingLynxRoute.Outils -> false
        PingLynxRoute.EsxProjects, PingLynxRoute.Settings, PingLynxRoute.PrivacyShield,
        PingLynxRoute.SmartDiagnose, PingLynxRoute.PingLynxAi, is PingLynxRoute.Tool -> true
    }
    BackHandler(enabled = isFullScreenOverlay) { currentRoute = lastTab.route }

    Scaffold(
        topBar = {
            if (!isFullScreenOverlay) CompactTopBar(
                status = statusState,
                preflight = preflightReport,
                onTapSsid = { lastTab = AppTab.STATUT; currentRoute = PingLynxRoute.Statut; onRefreshStatus() },
                onTapPreflight = { onRefreshPreflight(); showPreflight = true },
                onTapAi = { currentRoute = PingLynxRoute.PingLynxAi },
                onOpenSettings = { currentRoute = PingLynxRoute.Settings }
            )
        },
        bottomBar = {
            if (!isFullScreenOverlay) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 4.dp) {
                AppTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = currentRoute == tab.route,
                        onClick = { lastTab = tab; currentRoute = tab.route },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                }
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (currentRoute) {
                PingLynxRoute.Statut -> StatusDashboardScreen(
                    state = statusState,
                    unifiEnrichments = unifiEnrichments,
                    onSetMode = onSetDashboardMode,
                    onRefresh = onRefreshStatus,
                    onQuickAction = { action ->
                        when (action) {
                            QuickActionId.SMART_DIAGNOSE -> { currentRoute = PingLynxRoute.SmartDiagnose; runSmartDiagnoseAction() }
                            QuickActionId.ESX_PROJECTS -> { onEsxRefresh(); currentRoute = PingLynxRoute.EsxProjects }
                            QuickActionId.DEEP_SCAN -> {
                                lastTab = AppTab.RESEAU
                                reseauSubTab = ReseauSubTab.DISCOVERY
                                currentRoute = PingLynxRoute.Reseau
                                if (!discoveryState.isScanning) onDiscoveryScan()
                            }
                            QuickActionId.SPEEDTEST -> showSpeedtest = true
                            QuickActionId.PRIVACY_SHIELD -> currentRoute = PingLynxRoute.PrivacyShield
                            QuickActionId.PINGLYNX_AI -> currentRoute = PingLynxRoute.PingLynxAi
                        }
                    },
                    onTogglePinAction = onTogglePinQuickAction,
                    onMoveAction = onMoveQuickAction
                )
                PingLynxRoute.Reseau -> ReseauCombinedTab(
                    reseauSubTab, { reseauSubTab = it },
                    analyzerState, discoveryState, unifiEnrichments,
                    statusState.snapshot?.activeLink?.ssid.orEmpty(),
                    onAnalyzerTab, onAnalyzerToggleBand, onAnalyzerSpectrumBand, onAnalyzerCycleSort,
                    onDiscoveryCidr, onDiscoverySearch, onDiscoveryTag, onDiscoveryScan, onDiscoveryStop,
                    onDiscoverySelectHost, onDiscoveryPortScan, onDiscoveryPing, onDiscoveryTrace, onDiscoveryWol,
                    onOpenHostTool = { tool -> currentRoute = PingLynxRoute.Tool(tool) }
                )
                PingLynxRoute.Mapper -> Box(Modifier.fillMaxSize()) {
                    MapperScreen(mapperState, onMapperStartOrResume, onMapperPause, onMapperStop, onMapperBackdrop, onMapperCaptureGps, onMapperAddManualGps, onMapperClearGps, onMapperImportPlan, onMapperScale, onMapperRefreshSessions, onMapperCompare, onMapperCompareMode, onMapperCloseCompare, onMapperToggleFormat, onMapperPickSaf, onMapperConfirmExport, onMapperShareExport, onMapperConsumeToast)
                    if (unifiEnrichments.isNotEmpty()) {
                        val activeNorm = statusState.snapshot?.activeLink?.bssid?.let { WifiRadioModel.normalizeBssid(it) }
                        val chipData = activeNorm?.let { unifiEnrichments[it] } ?: unifiEnrichments.values.firstOrNull()
                        if (chipData != null) UnifiEnrichmentChip(chipData, compact = true, modifier = Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 8.dp))
                    }
                    Column(Modifier.align(Alignment.BottomStart).padding(start = 10.dp, bottom = 128.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallFloatingActionButton(
                            onClick = { onEsxRefresh(); currentRoute = PingLynxRoute.EsxProjects },
                            containerColor = PingLynxThemeTokens.colors.hudScrim, contentColor = MaterialTheme.colorScheme.secondary
                        ) { Icon(Icons.Rounded.FolderOpen, contentDescription = "Projets .esx", modifier = Modifier.size(18.dp)) }
                        SmallFloatingActionButton(
                            onClick = { showExportBundle = true },
                            containerColor = PingLynxThemeTokens.colors.hudScrim, contentColor = MaterialTheme.colorScheme.primary
                        ) { Icon(Icons.Rounded.PictureAsPdf, contentDescription = "Export PDF / ZIP", modifier = Modifier.size(18.dp)) }
                    }
                }
                PingLynxRoute.Outils -> Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton({ onEsxRefresh(); currentRoute = PingLynxRoute.EsxProjects }, Modifier.weight(1f).height(42.dp)) { Text("Projets .esx", maxLines = 1, style = MaterialTheme.typography.labelSmall) }
                        FilledTonalButton({ currentRoute = PingLynxRoute.PrivacyShield }, Modifier.weight(1f).height(42.dp)) { Text("Privacy", maxLines = 1, style = MaterialTheme.typography.labelSmall) }
                        FilledTonalButton({ showSpeedtest = true }, Modifier.weight(1f).height(42.dp)) { Text("Speedtest", maxLines = 1, style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton({ currentRoute = PingLynxRoute.Settings }, Modifier.weight(1f).height(42.dp)) { Text("Réglages", maxLines = 1, style = MaterialTheme.typography.labelSmall) }
                    }
                    ToolsHubScreen(
                        defaultHost = statusState.snapshot?.activeLink?.gatewayIp.orEmpty(),
                        onOpenToolRoute = { toolRoute -> currentRoute = PingLynxRoute.Tool(toolRoute) },
                        modifier = Modifier.weight(1f)
                    )
                }
                PingLynxRoute.PrivacyShield -> PrivacyShieldScreen(
                    activeCidr = discoveryState.cidr,
                    onBack = { currentRoute = lastTab.route }
                )
                PingLynxRoute.SmartDiagnose -> SmartDiagnoseScreen(
                    report = smartDiagReport,
                    isScanning = smartDiagRunning,
                    onBack = { currentRoute = lastTab.route },
                    onRunDiagnose = runSmartDiagnoseAction,
                    onAskAi = askAiFromDiagnose,
                    onExportMarkdown = exportSmartDiagMd
                )
                is PingLynxRoute.Tool -> {
                    val toolNav = currentRoute as PingLynxRoute.Tool
                    val activeLink = statusState.snapshot?.activeLink
                    ToolRouteHost(
                        route = toolNav.toolRoute,
                        settings = settingsState.settings,
                        activeSsid = activeLink?.ssid.orEmpty(),
                        activeBssid = activeLink?.bssid.orEmpty(),
                        defaultGateway = activeLink?.gatewayIp.orEmpty(),
                        defaultDns = activeLink?.dnsServers?.firstOrNull().orEmpty(),
                        analyzerState = analyzerState,
                        discoveryState = discoveryState,
                        smartDiagReport = smartDiagReport,
                        smartDiagRunning = smartDiagRunning,
                        onRunSmartDiagnose = runSmartDiagnoseAction,
                        onAskAiFromDiagnose = askAiFromDiagnose,
                        onExportSmartDiagMarkdown = exportSmartDiagMd,
                        onAnalyzerSpectrumBand = onAnalyzerSpectrumBand,
                        onLaunchIntent = onLaunchIntent,
                        onBack = { currentRoute = lastTab.route }
                    )
                }
                PingLynxRoute.PingLynxAi -> PingLynxAiScreen(
                    state = aiUiState,
                    onBack = { currentRoute = lastTab.route },
                    onInputChange = aiViewModel::onInputChange,
                    onSend = aiViewModel::sendQuery,
                    onToggleAnonymize = aiViewModel::toggleAnonymizeIdentifiers,
                    onClearHistory = aiViewModel::clearHistory,
                    onOpenSettings = { currentRoute = PingLynxRoute.Settings }
                )
                PingLynxRoute.EsxProjects -> EsxProjectsScreen(
                    state = esxProjectsState, pendingNewPlan = pendingNewPlan, onBack = { currentRoute = lastTab.route },
                    onRefresh = onEsxRefresh, onPickNewFloorplan = onEsxPickNewFloorplan,
                    onConfirmCreateProject = onEsxConfirmCreateProject, onDismissCreateProject = onEsxDismissCreateProject,
                    onPickImportEsx = onEsxPickImport, onOpenMapper = onEsxOpenMapper,
                    onRequestExportEsx = onEsxRequestExport, onConfirmUncalibratedExport = onEsxConfirmUncalibratedExport,
                    onDismissExportPreflight = onEsxDismissExportPreflight, onRenameProject = onEsxRename,
                    onDeleteProject = onEsxDelete, onDismissFeedback = onEsxDismissFeedback
                )
                PingLynxRoute.Settings -> PingLynxSettingsScreen(
                    state = settingsState, onBack = { currentRoute = lastTab.route },
                    onSearchChange = onSettingsSearch, onToggleSection = onSettingsToggleSection,
                    onApplyPreset = onSettingsApplyPreset, onUpdateSettings = onSettingsUpdate,
                    onResetSection = onSettingsResetSection, onResetAll = onSettingsResetAll,
                    onPickSafFolder = onMapperPickSaf, onExportBackupJson = onSettingsExportBackup,
                    onImportBackupJson = onSettingsImportBackup, onExportCrashLogs = onSettingsExportLogs,
                    onRefreshPreflight = onRefreshPreflight, onDisableThrottle = onDisableThrottle
                )
            }
        }
    }

    if (showPreflight) PreflightFixerSheet(preflightReport, preflightFeedback, onRefreshPreflight, onDisableThrottle, onRequestPermissions, onLaunchIntent) { showPreflight = false }
    if (showSpeedtest) PingLynxSpeedtestSheet(
        settings = settingsState.settings,
        ssid = statusState.snapshot?.activeLink?.ssid.orEmpty(),
        bssid = statusState.snapshot?.activeLink?.bssid.orEmpty(),
        onDismiss = { showSpeedtest = false }
    )
    if (showExportBundle) ExportBundleSheet(
        state = mapperState, onToggleFormat = onMapperToggleFormat, onRequestSafFolder = onMapperPickSaf,
        onConfirmBundleExport = { sel -> showExportBundle = false; if (onConfirmBundleExport != null) onConfirmBundleExport(sel) else onMapperConfirmExport() },
        onShareLastExport = onMapperShareExport, onDismiss = { showExportBundle = false },
        onAttachPcap = onOpenPcapBridge ?: { showExportBundle = false; currentRoute = PingLynxRoute.Tool(ToolRoute.PcapCapture) }
    )
}

@Composable
private fun CompactTopBar(
    status: StatusDashboardUiState, preflight: PreflightReport,
    onTapSsid: () -> Unit, onTapPreflight: () -> Unit, onTapAi: () -> Unit, onOpenSettings: () -> Unit
) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    val link = status.snapshot?.activeLink
    val ssidColor = link?.let { RfColorRamp.dbmToColor(it.rssiDbm.toDouble(), ext.heatmapPalette) } ?: cs.onSurfaceVariant
    val pfColor = when { preflight.blockingCount > 0 -> ext.statusError; preflight.warningCount > 0 -> ext.statusWarn; else -> ext.statusOk }
    Surface(color = cs.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.weight(1f, false).clip(RoundedCornerShape(18.dp)).background(cs.surfaceContainerHigh).border(0.8.dp, ext.hudBorder, RoundedCornerShape(18.dp)).clickable(onClick = onTapSsid).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(ssidColor))
                    Text(link?.ssid?.ifBlank { "Wi-Fi" } ?: "Hors ligne", style = MaterialTheme.typography.labelMedium, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, false))
                    if (link != null) Text("${link.rssiDbm}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ssidColor)
                }
                Spacer(Modifier.weight(1f))
                Row(Modifier.clip(RoundedCornerShape(14.dp)).background(pfColor.copy(alpha = 0.14f)).border(1.dp, pfColor.copy(alpha = 0.65f), RoundedCornerShape(14.dp)).clickable(onClick = onTapPreflight).padding(horizontal = 9.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(pfColor))
                    Text(if (preflight.blockingCount > 0) "${preflight.blockingCount}!" else if (preflight.warningCount > 0) "${preflight.warningCount}" else "OK", style = MonoNumericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold), color = pfColor)
                }
                IconButton(onClick = onTapAi, modifier = Modifier.size(44.dp)) { Icon(Icons.Rounded.AutoAwesome, contentDescription = "PingLynx AI", tint = ext.accentCyan) }
                IconButton(onClick = onOpenSettings, modifier = Modifier.size(44.dp)) { Icon(Icons.Rounded.Settings, contentDescription = "Paramètres", tint = cs.onSurface) }
            }
            HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
        }
    }
}

private enum class ReseauSubTab(val label: String) {
    ANALYZER("Analyseur RF"),
    DISCOVERY("Découverte"),
    TOPOLOGY("Topologie"),
    GUARD("Guard")
}

@Composable
private fun ReseauCombinedTab(
    subTab: ReseauSubTab, onSubTab: (ReseauSubTab) -> Unit,
    analyzerState: AnalyzerUiState, discoveryState: DiscoveryUiState, unifiEnrichments: Map<String, UnifiApEnrichment>,
    activeSsid: String,
    onAnalyzerTab: (AnalyzerTab) -> Unit, onToggleBand: (RfBand) -> Unit, onSpecBand: (RfBand) -> Unit, onSort: () -> Unit,
    onCidr: (String) -> Unit, onSearch: (String) -> Unit, onTag: (String?) -> Unit, onScan: () -> Unit, onStop: () -> Unit,
    onSelectHost: (DiscoveredLanHost?) -> Unit, onPortScan: (String) -> Unit, onPing: (String) -> Unit, onTrace: (String) -> Unit, onWol: (DiscoveredLanHost) -> Unit,
    onOpenHostTool: (ToolRoute) -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ReseauSubTab.entries.forEach { t ->
                FilterChip(subTab == t, { onSubTab(t) }, { Text(t.label, style = MaterialTheme.typography.labelSmall) })
            }
        }
        when (subTab) {
            ReseauSubTab.ANALYZER -> AnalyseurTab(analyzerState, unifiEnrichments, onAnalyzerTab, onToggleBand, onSpecBand, onSort)
            ReseauSubTab.DISCOVERY -> ReseauTab(discoveryState, onCidr, onSearch, onTag, onScan, onStop, onSelectHost, onPortScan, onPing, onTrace, onWol, onOpenHostTool)
            ReseauSubTab.TOPOLOGY -> Topology3DCanvas(
                hosts = discoveryState.hosts,
                onSelectHost = { host ->
                    onSelectHost(host)
                    onSubTab(ReseauSubTab.DISCOVERY)
                }
            )
            ReseauSubTab.GUARD -> NetworkGuardScreen(
                activeSsid = activeSsid,
                activeCidr = discoveryState.cidr,
                onInspectIp = { ip ->
                    val match = discoveryState.hosts.firstOrNull { it.ip == ip }
                    if (match != null) onSelectHost(match) else onSearch(ip)
                    onSubTab(ReseauSubTab.DISCOVERY)
                }
            )
        }
    }
}

@Composable
private fun AnalyseurTab(state: AnalyzerUiState, unifiEnrichments: Map<String, UnifiApEnrichment>, onTab: (AnalyzerTab) -> Unit, onToggleBand: (RfBand) -> Unit, onSpecBand: (RfBand) -> Unit, onSort: () -> Unit) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AnalyzerTab.entries.forEach { t -> FilterChip(state.activeTab == t, { onTab(t) }, { Text(t.label) }) }
        }
        if (state.activeTab == AnalyzerTab.WIFI || state.activeTab == AnalyzerTab.SPECTRUM) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(RfBand.GHZ_2_4 to "2.4G", RfBand.GHZ_5 to "5G", RfBand.GHZ_6 to "6G").forEach { (b, lbl) ->
                    val sel = if (state.activeTab == AnalyzerTab.SPECTRUM) state.spectrumBand == b else b in state.selectedBands
                    FilterChip(sel, { if (state.activeTab == AnalyzerTab.SPECTRUM) onSpecBand(b) else onToggleBand(b) }, { Text(lbl, style = MaterialTheme.typography.labelSmall) })
                }
                Spacer(Modifier.weight(1f))
                if (state.activeTab == AnalyzerTab.WIFI) TextButton(onSort) { Text(state.sortMode.label, style = MaterialTheme.typography.labelSmall) }
            }
        }
        when (state.activeTab) {
            AnalyzerTab.SPECTRUM -> {
                state.recommendation?.let { Text("Meilleur canal: ${it.recommendedChannel} (congestion ${it.congestionScore}/100)", style = MaterialTheme.typography.labelMedium, color = ext.statusOk, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) }
                AndroidView(factory = { SpectrumChannelView(it) }, update = { it.submit(state.spectrumBand, state.wifiSnapshot?.overlapCurves.orEmpty()) }, modifier = Modifier.fillMaxWidth().height(260.dp).padding(10.dp))
            }
            AnalyzerTab.WIFI -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.sortedAps.isEmpty()) item { Text("Aucun AP détecté.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(12.dp)) }
                items(state.sortedAps, key = { it.bssid }) { ap -> InfoCard {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                        Text(ap.ssid.ifBlank { "<caché>" }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("${ap.rssiDbm} dBm", style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = RfColorRamp.dbmToColor(ap.rssiDbm.toDouble(), ext.heatmapPalette))
                    }
                    Text("${ap.bssid} · ch ${ap.channel ?: "-"} · ${ap.channelWidthMhz}MHz · ${ap.vendor ?: ap.security}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    WifiRadioModel.normalizeBssid(ap.bssid)?.let { unifiEnrichments[it] }?.let { UnifiEnrichmentChip(it, compact = false) }
                } }
            }
            AnalyzerTab.CELLULAR -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val cells = state.cellularSnapshot?.let { it.servingCells + it.neighborCells }.orEmpty()
                if (cells.isEmpty()) item { Text("Cellulaire: ${state.cellularSnapshot?.availability?.name ?: "indisponible"}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(12.dp)) }
                items(cells) { c -> InfoCard { Text("${c.tech.name}${if (c.isServing) " · SERVING" else ""} · ${c.operator} · ${c.primarySignalDbm ?: "--"} dBm · PCI ${c.pci ?: "-"}", style = MonoNumericStyle.copy(fontSize = 11.sp)) } }
            }
            AnalyzerTab.BLE -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val devs = state.bleSnapshot?.devices.orEmpty()
                if (devs.isEmpty()) item { Text("BLE: ${state.bleSnapshot?.availability?.name ?: BleAvailability.DISABLED_BY_SETTINGS.name}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(12.dp)) }
                items(devs, key = { it.macAddress }) { d -> InfoCard { Text("${d.name ?: d.vendor ?: d.macAddress} · ${d.rssiDbm} dBm · ~%.1fm".format(Locale.US, d.estimatedDistanceMeters), style = MonoNumericStyle.copy(fontSize = 11.sp)) } }
            }
        }
    }
}

@Composable
private fun ReseauTab(
    state: DiscoveryUiState, onCidr: (String) -> Unit, onSearch: (String) -> Unit, onTag: (String?) -> Unit,
    onScan: () -> Unit, onStop: () -> Unit, onSelectHost: (DiscoveredLanHost?) -> Unit,
    onPortScan: (String) -> Unit, onPing: (String) -> Unit, onTrace: (String) -> Unit, onWol: (DiscoveredLanHost) -> Unit,
    onOpenHostTool: (ToolRoute) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(state.cidr, onCidr, label = { Text("CIDR") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(if (state.isScanning) onStop else onScan, Modifier.height(52.dp)) { Text(if (state.isScanning) "Stop" else "Scan") }
        }
        if (state.isScanning && state.totalCount > 0) LinearProgressIndicator({ state.scannedCount.toFloat() / state.totalCount.coerceAtLeast(1) }, Modifier.fillMaxWidth())
        OutlinedTextField(state.searchQuery, onSearch, placeholder = { Text("Rechercher IP, nom, vendeur…") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("ssh" to "SSH", "http" to "HTTP", "smb" to "SMB", "ubnt" to "UBNT", "printer" to "Printer").forEach { (k, lbl) ->
                FilterChip(state.selectedTag == k, { onTag(k) }, { Text(lbl, style = MaterialTheme.typography.labelSmall) })
            }
        }
        state.error?.let { Text(it, color = cs.error, style = MaterialTheme.typography.bodySmall) }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(state.filteredHosts, key = { it.ip }) { h -> InfoCard(onClick = { onSelectHost(h) }) {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                    Text(h.ip, style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold))
                    Text(h.vendor.ifBlank { h.mac.orEmpty() }, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (h.hostname.isNotBlank() || h.openPorts.isNotEmpty()) Text("${h.hostname} ${if (h.openPorts.isNotEmpty()) "· :${h.openPorts.sorted().joinToString(",")}" else ""}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } }
        }
    }
    state.selectedHost?.let { host ->
        AlertDialog(onDismissRequest = { onSelectHost(null) }, title = { Text(host.ip) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${host.hostname.ifBlank { "Hôte" }} · ${host.vendor.ifBlank { "-" }} · ${host.mac ?: "MAC -"}", style = MaterialTheme.typography.bodySmall)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssistChip({ onPortScan(host.ip) }, { Text("Ports") }); AssistChip({ onPing(host.ip) }, { Text("Ping") })
                    AssistChip({ onTrace(host.ip) }, { Text("Trace") }); AssistChip({ onWol(host) }, { Text("WOL") })
                    AssistChip({ onSelectHost(null); onOpenHostTool(ToolRoute.SshTerminal(host.ip)) }, { Text("SSH") })
                    AssistChip({ onSelectHost(null); onOpenHostTool(ToolRoute.SnmpMib(host.ip)) }, { Text("SNMP") })
                }
                if (state.toolTitle.isNotBlank()) Text(state.toolTitle, style = MaterialTheme.typography.labelMedium, color = cs.primary)
                if (state.toolLines.isNotEmpty()) Text(state.toolLines.joinToString("\n"), style = MonoNumericStyle.copy(fontSize = 10.sp), modifier = Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()))
            }
        }, confirmButton = { TextButton({ onSelectHost(null) }) { Text("Fermer") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PreflightFixerSheet(report: PreflightReport, feedback: String?, onRefresh: () -> Unit, onDisableThrottle: () -> Unit, onRequestPerms: (Array<String>) -> Unit, onLaunchIntent: (Intent) -> Unit, onDismiss: () -> Unit) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("Preflight (${report.blockingCount} bloquants · ${report.warningCount} alertes)", style = MaterialTheme.typography.titleSmall)
                IconButton(onRefresh) { Icon(Icons.Rounded.Refresh, "Re-vérifier") }
            }
            if (report.snapshot.wifiScanThrottleEnabled) Button(onDisableThrottle, Modifier.fillMaxWidth().height(48.dp)) { Text("Désactiver bridage Wi-Fi (1 clic)") }
            if (report.missingPermissions.isNotEmpty()) OutlinedButton({ onRequestPerms(report.missingPermissions.toTypedArray()) }, Modifier.fillMaxWidth().height(48.dp)) { Text("Accorder permissions (${report.missingPermissions.size})") }
            feedback?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = cs.primary) }
            LazyColumn(Modifier.heightIn(max = 280.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(report.items) { item ->
                    val c = when (item.severity) { PreflightSeverity.OK -> ext.statusOk; PreflightSeverity.WARNING -> ext.statusWarn; PreflightSeverity.BLOCKING -> ext.statusError }
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(cs.surfaceContainerHigh).padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(c))
                        Text(item.detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        if (!item.passed) when (item.action) {
                            PreflightActionKind.REQUEST_PERMISSION -> item.permission?.let { p -> TextButton({ onRequestPerms(arrayOf(p)) }) { Text("Fix") } }
                            PreflightActionKind.NONE -> Unit
                            else -> SystemPreflightEngine.intentForAction(item.action, report.snapshot.packageName)?.let { i -> TextButton({ onLaunchIntent(i) }) { Text("Ouvrir") } }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UnifiEnrichmentChip(u: UnifiApEnrichment, compact: Boolean, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val label = listOfNotNull(u.apName.ifBlank { null }, u.uplinkPort?.let { "P$it" }, u.poeWatts?.let { String.format(Locale.US, "%.1fW", it) }, (u.vapClientCount ?: u.apTotalClients)?.let { "${it}c" }).joinToString(" · ")
    if (label.isBlank()) return
    Surface(color = cs.primaryContainer.copy(alpha = if (compact) 0.9f else 0.72f), shape = RoundedCornerShape(10.dp), border = BorderStroke(0.6.dp, cs.primary.copy(alpha = 0.55f)), modifier = modifier) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = if (compact) 4.dp else 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(Icons.Rounded.Router, null, tint = cs.primary, modifier = Modifier.size(12.dp))
            Text(label, style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium), color = cs.onPrimaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun InfoCard(onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.8.dp, PingLynxThemeTokens.colors.hudBorder), modifier = Modifier.fillMaxWidth().let { m -> if (onClick != null) m.clickable(onClick = onClick) else m }) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
    }
}
