package com.example.wiprober

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.system.SafeIntentLauncher
import com.example.wiprober.engine.ai.AndroidKeystoreAiApiKeyStore
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.SystemPreflightEngine
import com.example.wiprober.mapper.engine.ThrottleDisableResult
import io.pinglynx.feature.settings.ArCoreAvailabilityUi
import io.pinglynx.feature.settings.SettingsDependencies
import io.pinglynx.feature.settings.SettingsEvent
import io.pinglynx.feature.settings.SettingsViewModel
import java.io.File
import com.example.wiprober.ui.PingLynxAppShell
import com.example.wiprober.ui.PingLynxRoute
import com.example.wiprober.ui.ai.AiAppAdapters
import com.example.wiprober.ui.analyzer.AnalyzerAppAdapters
import com.example.wiprober.ui.overlay.FloatingRfHudService
import io.pinglynx.feature.ai.AiAssistantViewModel
import io.pinglynx.feature.analyzer.AnalyzerViewModel
import io.pinglynx.feature.dashboard.DashboardViewModel
import com.example.wiprober.ui.discovery.DiscoveryAppAdapters
import io.pinglynx.feature.discovery.DiscoveryViewModel
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.ui.features.mapper.MapperCallbacks
import com.example.wiprober.ui.features.mapper.MapperViewModel
import com.example.wiprober.ui.projects.ProjectsAppAdapters
import io.pinglynx.feature.projects.ProjectsEvent
import io.pinglynx.feature.projects.ProjectsViewModel
import com.example.wiprober.ui.sysadmin.SysadminAppAdapters
import io.pinglynx.feature.sysadmin.SysadminSessionViewModel
import io.pinglynx.feature.sysadmin.SysadminUtilitiesViewModel
import com.example.wiprober.ui.theme.PingLynxTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Single-activity Jetpack Compose Material 3 entry point uniting Statut, Réseau,
 * Mapper, Outils, Projets `.esx`, and Settings under [PingLynxTheme].
 */
class MainActivity : ComponentActivity() {

    private val statusVm: DashboardViewModel by viewModels { DashboardViewModel.Factory(this) }
    private val analyzerVm: AnalyzerViewModel by viewModels {
        AnalyzerViewModel.factory(AnalyzerAppAdapters.createDependencies(applicationContext))
    }
    private val discoveryVm: DiscoveryViewModel by viewModels {
        DiscoveryViewModel.factory(
            DiscoveryAppAdapters.createDependencies(applicationContext) { settingsVm.state.value.settings }
        )
    }
    private val mapperVm: MapperViewModel by viewModels { MapperViewModel.Factory(this) }
    private val esxProjectsVm: ProjectsViewModel by viewModels {
        ProjectsViewModel.factory(ProjectsAppAdapters.createDependencies(applicationContext))
    }
    private val sysadminDeps by lazy {
        SysadminAppAdapters.createDependencies(applicationContext) { settingsVm.state.value.settings }
    }
    private val sysadminSessionVm: SysadminSessionViewModel by viewModels {
        SysadminSessionViewModel.factory(sysadminDeps)
    }
    private val sysadminUtilitiesVm: SysadminUtilitiesViewModel by viewModels {
        SysadminUtilitiesViewModel.factory(sysadminDeps)
    }
    private val aiAssistantVm: AiAssistantViewModel by viewModels {
        AiAssistantViewModel.factory(AiAppAdapters.createDependencies(applicationContext))
    }
    private val aiApiKeyStore by lazy { AndroidKeystoreAiApiKeyStore(applicationContext) }
    private val settingsVm: SettingsViewModel by viewModels {
        SettingsViewModel.Factory(
            SettingsDependencies(
                settingsRepo = MapperSettingsRepository(applicationContext),
                preflightEngine = preflightEngine,
                apiKeyStore = aiApiKeyStore,
                logsDirProvider = { File(filesDir, CrashAndLogManager.LOG_DIR_NAME) },
                arCoreStatus = ArCoreAvailabilityUi()
            )
        )
    }

    private val preflightEngine by lazy { SystemPreflightEngine(this) }
    private val preflightFeedback = MutableStateFlow<String?>(null)
    private val externalRoute = MutableStateFlow<PingLynxRoute?>(null)
    private val overlayPermissionGranted = MutableStateFlow(true)
    private val floatingHudRunning = MutableStateFlow(false)
    private var pendingExportProjectId: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshPreflight() }

    private val safFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        settingsVm.persistSafTreeUri(contentResolver, uri)
        mapperVm.updateSafTreeUri(uri.toString())
        Toast.makeText(this, "Dossier SAF enregistré", Toast.LENGTH_SHORT).show()
    }

    private val floorplanPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        mapperVm.importFloorplan(uri)
    }

    private val newProjectPlanPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        esxProjectsVm.onFloorplanPicked(uri.toString())
    }

    private val importEsxLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        esxProjectsVm.importEsx(uri.toString())
    }

    private val exportEsxLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.ekahau.esx")
    ) { uri ->
        val projectId = pendingExportProjectId
        pendingExportProjectId = null
        if (uri != null && projectId != null) {
            esxProjectsVm.exportToDestination(projectId, uri.toString())
        }
    }

    private val exportBackupJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> if (uri != null) settingsVm.exportBackupToUri(contentResolver, uri) }

    private val importBackupJsonLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) settingsVm.importBackupFromUri(contentResolver, uri) }

    private val exportCrashLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri -> if (uri != null) settingsVm.exportCrashLogsToUri(contentResolver, uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        mapperVm.attachCameraLifecycle(this)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    settingsVm.state.collect { st ->
                        if (st.settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        aiAssistantVm.syncSettings(st.settings)
                    }
                }
                launch {
                    settingsVm.events.collect { ev ->
                        if (ev is SettingsEvent.Toast) Toast.makeText(this@MainActivity, ev.message, Toast.LENGTH_SHORT).show()
                    }
                }
                launch {
                    esxProjectsVm.events.collect { ev ->
                        when (ev) {
                            is ProjectsEvent.LaunchSafCreateEsx -> {
                                pendingExportProjectId = ev.projectId
                                exportEsxLauncher.launch(ev.suggestedFileName)
                            }
                            is ProjectsEvent.OpenProjectInMapper -> {
                                openProjectInMapper(ev.projectId)
                            }
                            is ProjectsEvent.ShowMessage -> {
                                Toast.makeText(this@MainActivity, ev.message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
        }

        handleIncomingEsxIntent(intent)

        setContent {
            val statusState by statusVm.state.collectAsStateWithLifecycle()
            val analyzerState by analyzerVm.state.collectAsStateWithLifecycle()
            val mapperState by mapperVm.state.collectAsStateWithLifecycle()
            val mapperApProfiles by mapperVm.apCatalogProfiles.collectAsStateWithLifecycle()
            val esxProjectsState by esxProjectsVm.state.collectAsStateWithLifecycle()
            val settingsState by settingsVm.state.collectAsStateWithLifecycle()
            val preflightReport by preflightEngine.report.collectAsStateWithLifecycle()
            val pfFeedback by preflightFeedback.collectAsStateWithLifecycle()
            val extRoute by externalRoute.collectAsStateWithLifecycle()
            val overlayGranted by overlayPermissionGranted.collectAsStateWithLifecycle()
            val hudRunning by floatingHudRunning.collectAsStateWithLifecycle()
            val mergedAnalyzerState = analyzerState.copy(
                overlayPermissionGranted = overlayGranted,
                floatingHudRunning = hudRunning
            )

            PingLynxTheme(
                themeMode = settingsState.settings.uiTheme,
                heatmapPalette = settingsState.settings.heatmapPalette
            ) {
                PingLynxAppShell(
                    statusState = statusState,
                    analyzerState = mergedAnalyzerState,
                    discoveryVm = discoveryVm,
                    mapperState = mapperState,
                    esxProjectsState = esxProjectsState,
                    settingsState = settingsState,
                    preflightReport = preflightReport,
                    preflightFeedback = pfFeedback,
                    externalRoute = extRoute,
                    onConsumeExternalRoute = { externalRoute.value = null },
                    onRefreshStatus = statusVm::refreshNow,
                    onSetDashboardMode = statusVm::setDashboardMode,
                    onTogglePinQuickAction = statusVm::togglePinQuickAction,
                    onMoveQuickAction = statusVm::moveQuickAction,
                    onRefreshPreflight = ::refreshPreflight,
                    onDisableThrottle = ::disableWifiThrottlingOneClick,
                    onRequestPermissions = { perms -> permissionLauncher.launch(perms) },
                    onLaunchIntent = ::safeStart,
                    sysadminSessionVm = sysadminSessionVm,
                    sysadminUtilitiesVm = sysadminUtilitiesVm,
                    aiAssistantVm = aiAssistantVm,
                    aiApiKeyStore = aiApiKeyStore,
                    onAnalyzerTab = analyzerVm::selectTab,
                    onAnalyzerToggleBand = analyzerVm::toggleBand,
                    onAnalyzerSpectrumBand = analyzerVm::selectSpectrumBand,
                    onAnalyzerCycleSort = analyzerVm::cycleSortMode,
                    onAnalyzerRefresh = analyzerVm::refresh,
                    onAnalyzerToggleFloatingHud = ::toggleFloatingHud,
                    onAnalyzerOpenOverlaySettings = { SafeIntentLauncher.launchRemediation(this@MainActivity, RemediationAction.OpenOverlaySettings) },
                    mapperCallbacks = MapperCallbacks(
                        onStartOrResume = mapperVm::startOrResume,
                        onPause = mapperVm::pause,
                        onStop = mapperVm::stopSession,
                        onSelectBackdrop = mapperVm::selectBackdrop,
                        onSelectTrackingMode = mapperVm::selectTrackingMode,
                        onCameraPermissionChanged = mapperVm::onCameraPermissionChanged,
                        onBindPreviewSurface = mapperVm::bindPreviewSurface,
                        onSelectScanInterval = mapperVm::setScanIntervalMs,
                        onSelectLayer = mapperVm::selectLayer,
                        onUndoLastPoint = { mapperVm.undoLastPoints() },
                        onRemeasureLastPoint = mapperVm::remeasureLastPoint,
                        onToggleRoamingStress = mapperVm::toggleRoamingStress,
                        onCaptureGpsAnchor = mapperVm::captureCurrentGpsAnchor,
                        onAddManualGpsAnchor = mapperVm::addGpsAnchor,
                        onClearAnchors = mapperVm::clearAnchors,
                        onRequestFloorplanImport = { floorplanPicker.launch(arrayOf("image/*")) },
                        onUpdateFloorplanScale = mapperVm::updateFloorplanScale,
                        onExtractFloorplanWalls = mapperVm::extractWallsFromFloorplan,
                        onToggleWallDrawMode = mapperVm::toggleWallDrawMode,
                        onSelectWallMaterial = mapperVm::selectWallMaterial,
                        onAddManualWall = mapperVm::addManualWall,
                        onUndoWall = mapperVm::undoLastWall,
                        onClearWalls = mapperVm::clearWalls,
                        onSelectProject = mapperVm::selectProject,
                        onCreateProject = mapperVm::createProject,
                        onSelectFloor = mapperVm::selectFloor,
                        onCreateFloor = mapperVm::createFloor,
                        onAddTextNotePin = mapperVm::addTextNotePin,
                        onRequestPhotoPin = { Toast.makeText(this@MainActivity, "Capture photo PIN indisponible ici", Toast.LENGTH_SHORT).show() },
                        onSelectPhotoPin = mapperVm::selectPhotoPin,
                        onRefreshSessions = mapperVm::refreshSavedSessions,
                        onCompareSessions = mapperVm::compareSessions,
                        onSetCompareMode = mapperVm::setCompareMode,
                        onCloseComparison = mapperVm::closeComparison,
                        onToggleMergeSession = mapperVm::toggleMergeSession,
                        onMergeApSurveys = mapperVm::mergeSelectedApSurveys,
                        onClearCompositeHeatmap = mapperVm::clearCompositeHeatmap,
                        onToggleExportFormat = mapperVm::toggleExportFormat,
                        onRequestSafFolder = { safFolderLauncher.launch(null) },
                        onConfirmExport = { mapperVm.exportActiveSession(preflightReport) },
                        onShareLastExport = { mapperVm.createShareIntent()?.let(::safeStart) },
                        onConsumeToast = mapperVm::consumeToast,
                        onRetryEngine = mapperVm::retryEngine,
                        onOpenEsxProjects = {},
                        onOpenExportBundle = {},
                        onSetSimMode = mapperVm::setSimMode,
                        onSetSimBand = mapperVm::setSimBand,
                        onSelectSimProfile = mapperVm::selectSimProfile,
                        onSelectSimWallMaterial = mapperVm::selectSimWallMaterial,
                        onSelectSimTool = mapperVm::selectSimTool,
                        onSelectVirtualAp = mapperVm::selectVirtualAp,
                        onAddVirtualAp = mapperVm::addVirtualAp,
                        onMoveVirtualAp = mapperVm::moveVirtualAp,
                        onRotateVirtualAp = mapperVm::rotateVirtualAp,
                        onRemoveVirtualAp = mapperVm::removeVirtualAp,
                        onUndoSimWall = mapperVm::undoLastWall
                    ),
                    mapperErrorFlow = mapperVm.errors,
                    mapperApCatalogProfiles = mapperApProfiles,
                    onEsxRefresh = esxProjectsVm::refresh,
                    onEsxPickNewFloorplan = { newProjectPlanPicker.launch(arrayOf("image/*")) },
                    onEsxConfirmCreateProject = esxProjectsVm::createProject,
                    onEsxDismissCreateProject = esxProjectsVm::dismissFloorplanSelection,
                    onEsxPickImport = { importEsxLauncher.launch(arrayOf("application/vnd.ekahau.esx", "application/zip", "application/octet-stream")) },
                    onEsxOpenMapper = esxProjectsVm::openProjectInMapper,
                    onEsxRequestExport = esxProjectsVm::requestExport,
                    onEsxConfirmUncalibratedExport = esxProjectsVm::confirmUncalibratedExport,
                    onEsxDismissExportPreflight = esxProjectsVm::dismissExportPreflight,
                    onEsxVerifyIntegrity = esxProjectsVm::verifyBaseEsxIntegrity,
                    onEsxRename = esxProjectsVm::renameProject,
                    onEsxDelete = esxProjectsVm::deleteProject,
                    onEsxDismissFeedback = esxProjectsVm::consumeFeedback,
                    onSettingsSearch = settingsVm::setSearchQuery,
                    onSettingsToggleSection = settingsVm::toggleSection,
                    onSettingsApplyPreset = settingsVm::applyPreset,
                    onSettingsUpdate = settingsVm::updateSettings,
                    onSettingsResetSection = settingsVm::resetSection,
                    onSettingsResetAll = settingsVm::resetAll,
                    onSettingsExportBackup = { exportBackupJsonLauncher.launch("pinglynx_settings.json") },
                    onSettingsImportBackup = { importBackupJsonLauncher.launch(arrayOf("application/json")) },
                    onSettingsExportLogs = { exportCrashLogsLauncher.launch("pinglynx_diagnostics.txt") }
                )
            }
        }
        refreshPreflight()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingEsxIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshOverlayState()
        refreshPreflight()
    }

    private fun refreshOverlayState() {
        overlayPermissionGranted.value = Settings.canDrawOverlays(this)
        floatingHudRunning.value = FloatingRfHudService.isRunning
    }

    private fun toggleFloatingHud() {
        if (FloatingRfHudService.isRunning) {
            FloatingRfHudService.stop(this)
            floatingHudRunning.value = false
        } else {
            val started = FloatingRfHudService.start(this)
            floatingHudRunning.value = started
            if (!started) SafeIntentLauncher.launchRemediation(this, RemediationAction.OpenOverlaySettings)
        }
    }

    private fun openProjectInMapper(projectId: String) {
        lifecycleScope.launch {
            when (val res = ProjectsAppAdapters.loadProjectForMapper(applicationContext, projectId)) {
                is AppResult.Success -> {
                    val opened = res.value
                    mapperVm.importFloorplan(
                        Uri.fromFile(opened.activeFloor.mapFile),
                        opened.activeFloor.metersPerUnit ?: 0.05
                    )
                    externalRoute.value = PingLynxRoute.Mapper
                }
                is AppResult.Failure -> {
                    Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun handleIncomingEsxIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        externalRoute.value = PingLynxRoute.EsxProjects
        esxProjectsVm.importEsx(uri.toString())
    }

    private fun refreshPreflight() {
        lifecycleScope.launch { runCatching { preflightEngine.refresh() } }
        settingsVm.refreshPreflight()
    }

    private fun disableWifiThrottlingOneClick() {
        lifecycleScope.launch {
            when (val res = preflightEngine.disableWifiThrottlingOneClick()) {
                is ThrottleDisableResult.Disabled -> preflightFeedback.value = "Bridage désactivé (${res.via.name})"
                is ThrottleDisableResult.ActionRequired -> {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("ADB PingLynx", res.adbGrantCommand))
                    preflightFeedback.value = "Commande ADB copiée — ouvrez les Options développeur"
                    safeStart(Intent(res.intentAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }
    }

    private fun safeStart(intent: Intent) {
        runCatching { startActivity(intent) }
            .onFailure { Toast.makeText(this, "Impossible d'ouvrir l'écran demandé", Toast.LENGTH_SHORT).show() }
    }
}
