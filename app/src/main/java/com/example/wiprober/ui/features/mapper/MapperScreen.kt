package com.example.wiprober.ui.features.mapper

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.opengl.GLSurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.core.system.safeStartActivity
import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.roaming.RoamDropEvent
import com.example.wiprober.engine.roaming.RoamEventKind
import com.example.wiprober.mapper.engine.*
import com.example.wiprober.mapper.engine.tracking.ArCoreLiveSurfaceBridge
import com.example.wiprober.mapper.engine.tracking.ArCoreOptionalProvider
import com.example.wiprober.mapper.engine.tracking.CameraSessionOwner
import com.example.wiprober.mapper.engine.tracking.TrackingSource
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.RfColorRamp
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapperScreen(
    state: MapperUiState,
    onStartOrResume: () -> Unit, onPause: () -> Unit, onStop: () -> Unit,
    onSelectBackdrop: (MapperBackdrop) -> Unit,
    onCaptureGpsAnchor: () -> Unit, onAddManualGpsAnchor: (Double, Double) -> Unit, onClearAnchors: () -> Unit,
    onRequestFloorplanImport: () -> Unit, onUpdateFloorplanScale: (Double) -> Unit,
    onRefreshSessions: () -> Unit, onCompareSessions: (String, String) -> Unit,
    onSetCompareMode: (CompareMode) -> Unit, onCloseComparison: () -> Unit,
    onToggleExportFormat: (ExportFormat) -> Unit, onRequestSafFolder: () -> Unit,
    onConfirmExport: () -> Unit, onShareLastExport: () -> Unit, onConsumeToast: () -> Unit,
    onSelectLayer: (MapperOverlayLayer) -> Unit = {},
    onUndoLastPoint: () -> Unit = {},
    onToggleRoamingStress: () -> Unit = {},
    onSelectProject: (SiteProject) -> Unit = {},
    onCreateProject: (String, String) -> Unit = { _, _ -> },
    onSelectFloor: (FloorSurvey) -> Unit = {},
    onCreateFloor: (String, Int, Boolean) -> Unit = { _, _, _ -> },
    onAddTextNotePin: (String) -> Unit = {},
    onRequestPhotoPin: (String) -> Unit = {},
    onToggleMergeSession: (String) -> Unit = {},
    onMergeApSurveys: () -> Unit = {},
    onClearCompositeHeatmap: () -> Unit = {},
    onOpenEsxProjects: () -> Unit = {},
    onOpenExportBundle: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    var showGps by remember { mutableStateOf(false) }
    var showCmp by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showScale by remember { mutableStateOf(false) }
    var showSitePicker by remember { mutableStateOf(false) }
    var showPhotoNote by remember { mutableStateOf(false) }
    var showApMerge by remember { mutableStateOf(false) }
    val snack = remember { SnackbarHostState() }

    val ctx = LocalContext.current
    val storeOwner = LocalViewModelStoreOwner.current
    val mapperVm = remember(storeOwner, ctx) {
        storeOwner?.let { runCatching { ViewModelProvider(it, MapperViewModel.Factory(ctx))[MapperViewModel::class.java] }.getOrNull() }
    }
    var hasCam by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var pendingCamGranted by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingCamDenied by remember { mutableStateOf<(() -> Unit)?>(null) }
    val camPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCam = granted
        mapperVm?.onCameraPermissionChanged(granted)
        val onOk = pendingCamGranted; val onDeny = pendingCamDenied
        pendingCamGranted = null; pendingCamDenied = null
        if (granted) onOk?.invoke() else onDeny?.invoke()
    }
    fun runWithCamera(onDenied: (() -> Unit)? = null, onGranted: () -> Unit) {
        if (hasCam) onGranted()
        else { pendingCamGranted = onGranted; pendingCamDenied = onDenied; camPermLauncher.launch(Manifest.permission.CAMERA) }
    }
    val startAction: () -> Unit = {
        val mode = state.trackingStatus.requestedMode
        if (state.runState == MapperRunState.IDLE && !hasCam &&
            (mode == TrackingMode.AUTO_AR_VIO_PDR || mode == TrackingMode.NATIVE_VIO)
        ) {
            runWithCamera(onDenied = onStartOrResume, onGranted = onStartOrResume)
        } else onStartOrResume()
    }
    val toggleCameraBackdrop: () -> Unit = {
        if (state.backdrop == MapperBackdrop.CAMERA) {
            onSelectBackdrop(if (state.floorplan != null) MapperBackdrop.FLOORPLAN else MapperBackdrop.GRID)
        } else {
            runWithCamera(onGranted = { onSelectBackdrop(MapperBackdrop.CAMERA) })
        }
    }

    LaunchedEffect(state.toastMessage) { state.toastMessage?.let { snack.showSnackbar(it, duration = SnackbarDuration.Short); onConsumeToast() } }
    Box(modifier.fillMaxSize().background(ext.canvasBg)) {
        Column(Modifier.fillMaxSize()) {
            MapperTopHud(
                state = state,
                onSelectBackdrop = onSelectBackdrop,
                onSelectTrackingMode = { target ->
                    when (target) {
                        TrackingMode.AUTO_AR_VIO_PDR, TrackingMode.NATIVE_VIO -> runWithCamera(
                            onDenied = { mapperVm?.selectTrackingMode(TrackingMode.PDR_ONLY) },
                            onGranted = { mapperVm?.selectTrackingMode(target); onSelectBackdrop(MapperBackdrop.CAMERA) }
                        )
                        else -> mapperVm?.selectTrackingMode(target)
                    }
                },
                onInstallArServices = {
                    val primary = ArCoreOptionalProvider.buildOptionalInstallIntent()
                    val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(ArCoreOptionalProvider.ARCORE_PLAY_WEB_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.safeStartActivity(primary, fallback)
                },
                onOpenScale = { showScale = true },
                onOpenSitePicker = { showSitePicker = true },
                onToggleRoaming = onToggleRoamingStress,
                onOpenDevOptions = { ctx.safeStartActivity(SystemPreflightEngine.developerOptionsIntent()) }
            )
            Box(Modifier.weight(1f).fillMaxWidth()) {
                state.comparison?.takeIf { state.activeLayer == MapperOverlayLayer.DIFF_DB || it.mode == CompareMode.SIDE_BY_SIDE }?.let {
                    ComparisonViewport(it, onSetCompareMode, onCloseComparison)
                } ?: MapperCanvasViewport(
                    state = state,
                    hasCam = hasCam,
                    onRequestCamera = { runWithCamera(onGranted = { onSelectBackdrop(MapperBackdrop.CAMERA) }) },
                    onToggleCameraBackdrop = toggleCameraBackdrop,
                    onBindPreviewSurface = { surface -> mapperVm?.bindPreviewSurface(surface) }
                )

                QuickFloatingControls(
                    runState = state.runState,
                    undoCount = state.undoCount,
                    activeLayer = state.activeLayer,
                    onPauseResume = { if (state.runState == MapperRunState.RECORDING) onPause() else startAction() },
                    onUndo = onUndoLastPoint,
                    onPhotoNote = { showPhotoNote = true },
                    onSelectLayer = { layer ->
                        onSelectLayer(layer)
                        mapperVm?.selectLayer(layer)
                    },
                    modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 10.dp, bottom = 12.dp)
                )

                Column(
                    modifier = Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(start = 10.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        SmallFloatingActionButton(
                            onClick = onOpenEsxProjects,
                            containerColor = ext.hudScrim, contentColor = MaterialTheme.colorScheme.secondary
                        ) { Icon(Icons.Rounded.FolderOpen, contentDescription = "Projets .esx", modifier = Modifier.size(18.dp)) }
                        SmallFloatingActionButton(
                            onClick = onOpenExportBundle,
                            containerColor = ext.hudScrim, contentColor = MaterialTheme.colorScheme.primary
                        ) { Icon(Icons.Rounded.PictureAsPdf, contentDescription = "Export PDF / ZIP", modifier = Modifier.size(18.dp)) }
                    }
                    when {
                        state.activeLayer == MapperOverlayLayer.DIFF_DB && state.comparison != null ->
                            DiffThermiqueLegend(meanDeltaDbm = state.comparison.meanDeltaDbm, modifier = Modifier.width(196.dp))
                        state.activeLayer == MapperOverlayLayer.RSSI && (state.heatmapGrid != null || state.sampleCount > 0L) ->
                            RssiScaleLegend(modifier = Modifier.width(184.dp))
                    }
                }
            }
            MapperBottomDock(
                state, startAction, onPause, onStop,
                { showGps = true }, onRequestFloorplanImport,
                { onRefreshSessions(); showCmp = true },
                { onRefreshSessions(); showApMerge = true },
                { showExport = true }
            )
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = 128.dp))
    }
    if (showGps) GpsAnchorDialog(state, onCaptureGpsAnchor, onAddManualGpsAnchor, onClearAnchors) { showGps = false }
    if (showCmp) CompareSessionsDialog(state.savedSessions, onCompareSessions) {
        showCmp = false
        if (state.comparison == null && state.activeLayer == MapperOverlayLayer.DIFF_DB) {
            onCloseComparison()
        }
    }
    if (showScale && state.floorplan != null) FloorplanScaleDialog(state.floorplan, onUpdateFloorplanScale) { showScale = false }
    if (showSitePicker) SiteFloorPickerDialog(state, onSelectProject, onCreateProject, onSelectFloor, onCreateFloor) { showSitePicker = false }
    if (showPhotoNote) PhotoNotePinDialog(state.photoPins.size, onAddTextNotePin, onRequestPhotoPin) { showPhotoNote = false }
    if (showApMerge) ApOnStickMergeModal(state, onToggleMergeSession, onMergeApSurveys, onClearCompositeHeatmap) { showApMerge = false }
    if (showExport) ExportConfirmSheet(state, onToggleExportFormat, onRequestSafFolder, onConfirmExport, onShareLastExport) { showExport = false }
}

@Composable
private fun MapperTopHud(
    state: MapperUiState,
    onSelectBackdrop: (MapperBackdrop) -> Unit,
    onSelectTrackingMode: (TrackingMode) -> Unit,
    onInstallArServices: () -> Unit,
    onOpenScale: () -> Unit,
    onOpenSitePicker: () -> Unit,
    onToggleRoaming: () -> Unit,
    onOpenDevOptions: () -> Unit
) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    val ts = state.trackingStatus
    val engineColor = when (state.trackingSource) {
        TrackingSource.ARCORE -> ext.statusOk
        TrackingSource.NATIVE_VIO -> cs.primary
        TrackingSource.GPS -> ext.anchorPin
        TrackingSource.PDR -> ext.statusWarn
    }
    Surface(color = ext.hudScrim, tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ActiveSiteFloorChip(state.siteFloorLabel, onOpenSitePicker)
                Spacer(Modifier.weight(1f))
                RoamingMosBadge(state.roamingActive, state.voipMos, state.roamDropCount, state.roamingCaps, onToggleRoaming)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val fpsTxt = if (ts.activeFps > 0.5f) " ${ts.activeFps.roundToInt()}fps" else ""
                Box(Modifier.clip(RoundedCornerShape(6.dp)).background(engineColor.copy(alpha = 0.18f)).border(1.dp, engineColor, RoundedCornerShape(6.dp)).padding(horizontal = 7.dp, vertical = 2.dp)) {
                    Text("${ts.label}$fpsTxt", style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = engineColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                HudMetric("%.1fm".format(Locale.US, state.distanceM), cs.onSurface)
                HudMetric("${state.steps}p", cs.onSurfaceVariant)
                HudMetric("${state.sampleCount}pts", cs.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                val wc = state.liveWifiDbm?.let { RfColorRamp.dbmToColor(it.toDouble(), ext.heatmapPalette) } ?: cs.onSurfaceVariant
                val apLabel = state.liveWifiSsid?.take(10)?.let { "$it " }.orEmpty()
                HudMetric(state.liveWifiDbm?.let { "$apLabel$it dBm" } ?: "Wi-Fi --", wc)
                val freshColor = if (state.isOsScanThrottled) ext.statusWarn else ext.statusOk
                val freshLabel = if (state.isOsScanThrottled) "CACHE OS" else "LIVE"
                Box(
                    Modifier.clip(RoundedCornerShape(4.dp))
                        .background(freshColor.copy(alpha = 0.18f))
                        .border(0.8.dp, freshColor, RoundedCornerShape(4.dp))
                        .clickable(enabled = state.isOsScanThrottled, onClick = onOpenDevOptions)
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                ) {
                    Text(freshLabel, style = MonoNumericStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold), color = freshColor, maxLines = 1)
                }
            }
            if (ts.arCoreReason != null || ts.canInstallArServices) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ts.arCoreReason?.let { reason ->
                        Text(reason, style = MonoNumericStyle.copy(fontSize = 10.sp), color = ext.statusWarn, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                    if (ts.canInstallArServices) {
                        Box(Modifier.clip(RoundedCornerShape(6.dp)).background(cs.primaryContainer).clickable(onClick = onInstallArServices).padding(horizontal = 8.dp, vertical = 3.dp)) {
                            Text("Installer AR", style = MaterialTheme.typography.labelSmall, color = cs.onPrimaryContainer)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ModeChip("ARCore", ts.requestedMode == TrackingMode.AUTO_AR_VIO_PDR) { onSelectTrackingMode(TrackingMode.AUTO_AR_VIO_PDR) }
                ModeChip("VIO Caméra", ts.requestedMode == TrackingMode.NATIVE_VIO) { onSelectTrackingMode(TrackingMode.NATIVE_VIO) }
                ModeChip("Plan / Grille", state.backdrop != MapperBackdrop.CAMERA) {
                    onSelectBackdrop(if (state.backdrop == MapperBackdrop.GRID && state.floorplan != null) MapperBackdrop.FLOORPLAN else MapperBackdrop.GRID)
                }
                ModeChip("PDR", ts.requestedMode == TrackingMode.PDR_ONLY) { onSelectTrackingMode(TrackingMode.PDR_ONLY) }
                if (state.floorplan != null && state.backdrop == MapperBackdrop.FLOORPLAN) {
                    Text("%.3fm/px".format(Locale.US, state.floorplan.metersPerPixel), style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.primary, modifier = Modifier.clip(RoundedCornerShape(4.dp)).clickable(onClick = onOpenScale).padding(horizontal = 4.dp, vertical = 2.dp))
                }
            }
        }
    }
    HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
}

@Composable
private fun ModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    Box(
        Modifier.clip(RoundedCornerShape(6.dp))
            .background(if (selected) cs.primaryContainer else cs.surfaceContainerHigh)
            .border(1.dp, if (selected) cs.primary else ext.hudBorder, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = if (selected) cs.onPrimaryContainer else cs.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun HudMetric(text: String, color: Color) = Text(text, style = MonoNumericStyle.copy(fontSize = 11.sp), color = color, maxLines = 1, softWrap = false)

@Composable
private fun MapperCanvasViewport(
    state: MapperUiState,
    hasCam: Boolean,
    onRequestCamera: () -> Unit,
    onToggleCameraBackdrop: () -> Unit,
    onBindPreviewSurface: (Preview.SurfaceProvider?) -> Unit
) {
    val ext = PingLynxThemeTokens.colors
    var pan by remember { mutableStateOf(Offset.Zero) }; var zoom by remember { mutableFloatStateOf(1f) }
    val floorBmp = rememberFloorplanBitmap(state.floorplan?.uriString.takeIf { state.backdrop == MapperBackdrop.FLOORPLAN })
    val activeGrid = when (state.activeLayer) {
        MapperOverlayLayer.DIFF_DB -> state.comparison?.diffGrid
        else -> state.compositeHeatmap?.compositeGrid ?: state.heatmapGrid
    }
    val isDiff = state.activeLayer == MapperOverlayLayer.DIFF_DB
    val arCoreOwnsCamera = state.cameraOwner == CameraSessionOwner.ARCORE || state.trackingSource == TrackingSource.ARCORE
    val showLiveVideo = state.backdrop == MapperBackdrop.CAMERA && hasCam
    val showLiveArCore = showLiveVideo && arCoreOwnsCamera
    val showLiveCameraX = showLiveVideo && !arCoreOwnsCamera
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTransformGestures { _, p, z, _ -> zoom = (zoom * z).coerceIn(0.4f, 6f); pan += p } }) {
        if (showLiveArCore) ArCameraBackgroundPreview(modifier = Modifier.fillMaxSize())
        if (showLiveCameraX) CameraBackgroundPreview(onBindPreviewSurface = onBindPreviewSurface, modifier = Modifier.fillMaxSize())
        HeatmapCanvas(
            grid = activeGrid, isDiff = isDiff,
            drawGrid = !showLiveVideo,
            isLiveVideoOverlay = showLiveVideo,
            apVendors = state.liveApVendors,
            modifier = Modifier.fillMaxSize(), floorplanBitmap = floorBmp, floorplanMetersPerPx = state.floorplan?.metersPerPixel ?: 0.05,
            path = state.path, aps = state.estimatedAps, deadzones = state.deadzones, anchors = state.anchors,
            photoPins = state.photoPins, roamDrops = if (state.activeLayer == MapperOverlayLayer.ROAM_DROPS || state.roamDropCount > 0) state.roamDropEvents else emptyList(),
            poseX = state.pose.xM, poseY = state.pose.yM, poseYawRad = state.pose.yawRad, pan = pan, zoom = zoom
        )
        Row(Modifier.align(Alignment.TopStart).padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallFloatingActionButton(
                onClick = onToggleCameraBackdrop,
                containerColor = if (state.backdrop == MapperBackdrop.CAMERA) MaterialTheme.colorScheme.primaryContainer else ext.hudScrim,
                contentColor = MaterialTheme.colorScheme.primary
            ) {
                Icon(if (state.backdrop == MapperBackdrop.CAMERA) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff, contentDescription = "Aperçu caméra AR/VIO", modifier = Modifier.size(18.dp))
            }
            if (state.backdrop == MapperBackdrop.CAMERA && hasCam && arCoreOwnsCamera) {
                Surface(color = ext.hudScrim, shape = RoundedCornerShape(6.dp)) {
                    Text("ARCore 6DoF actif", style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = ext.statusOk, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                }
            }
        }
        if (state.backdrop == MapperBackdrop.CAMERA && !hasCam) {
            Surface(color = ext.hudScrim, shape = RoundedCornerShape(10.dp), modifier = Modifier.align(Alignment.Center).padding(24.dp)) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Caméra requise pour AR/VIO", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    TextButton(onClick = onRequestCamera) { Text("Autoriser") }
                }
            }
        }
        if (pan != Offset.Zero || abs(zoom - 1f) > 0.05f) {
            SmallFloatingActionButton(onClick = { pan = Offset.Zero; zoom = 1f }, containerColor = ext.hudScrim, contentColor = MaterialTheme.colorScheme.primary, modifier = Modifier.align(Alignment.TopEnd).padding(10.dp)) {
                Icon(Icons.Rounded.MyLocation, contentDescription = "Recentrer", modifier = Modifier.size(18.dp))
            }
        }
        if (state.sampleCount == 0L && state.runState == MapperRunState.IDLE && state.compositeHeatmap == null && state.backdrop != MapperBackdrop.CAMERA) {
            Surface(color = ext.hudScrim, shape = RoundedCornerShape(8.dp), modifier = Modifier.align(Alignment.Center).padding(24.dp)) {
                Text("Appuyez sur Démarrer pour lancer la cartographie RF", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
            }
        }
    }
}

@Composable
private fun ComparisonViewport(cmp: SurveyComparisonState, onSetMode: (CompareMode) -> Unit, onClose: () -> Unit) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().background(cs.surfaceContainer).padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompareMode.entries.forEach { m -> FilterChip(cmp.mode == m, { onSetMode(m) }, { Text(m.label, style = MaterialTheme.typography.labelSmall) }) }
            Spacer(Modifier.weight(1f))
            Text("Δ %+.1f dB".format(Locale.US, cmp.meanDeltaDbm), style = MonoNumericStyle.copy(fontSize = 11.sp), color = if (cmp.meanDeltaDbm >= 0.0) ext.diffGain else ext.diffLoss)
            IconButton(onClose, Modifier.size(36.dp)) { Icon(Icons.Rounded.Close, "Fermer", Modifier.size(18.dp)) }
        }
        if (cmp.mode == CompareMode.SIDE_BY_SIDE) Row(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.weight(1f).fillMaxHeight().border(0.5.dp, ext.hudBorder)) { HeatmapCanvas(cmp.gridA, false, true, Modifier.fillMaxSize()); Text("A · ${cmp.sessionA.label}", style = MaterialTheme.typography.labelSmall, color = cs.onSurface, modifier = Modifier.background(ext.hudScrim).padding(4.dp)) }
            Box(Modifier.weight(1f).fillMaxHeight().border(0.5.dp, ext.hudBorder)) { HeatmapCanvas(cmp.gridB, false, true, Modifier.fillMaxSize()); Text("B · ${cmp.sessionB.label}", style = MaterialTheme.typography.labelSmall, color = cs.onSurface, modifier = Modifier.background(ext.hudScrim).padding(4.dp)) }
        } else Box(Modifier.weight(1f).fillMaxWidth()) {
            HeatmapCanvas(cmp.diffGrid, true, true, Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun HeatmapCanvas(
    grid: HeatmapGrid?, isDiff: Boolean, drawGrid: Boolean, modifier: Modifier = Modifier,
    isLiveVideoOverlay: Boolean = false,
    apVendors: Map<String, String> = emptyMap(),
    floorplanBitmap: ImageBitmap? = null, floorplanMetersPerPx: Double = 0.05,
    path: List<MapperPathPoint> = emptyList(), aps: List<EstimatedApLocation> = emptyList(),
    deadzones: List<DeadzoneCluster> = emptyList(), anchors: List<GeoAnchor> = emptyList(),
    photoPins: List<SitePhotoPin> = emptyList(), roamDrops: List<RoamDropEvent> = emptyList(),
    poseX: Double = 0.0, poseY: Double = 0.0, poseYawRad: Double = 0.0,
    pan: Offset = Offset.Zero, zoom: Float = 1f
) {
    val ext = PingLynxThemeTokens.colors
    val heatBmp = remember(grid?.version, grid?.cols, grid?.rows, isDiff, ext.heatmapPalette) {
        grid?.let { bakeHeatmapBitmap(it, isDiff, ext.heatmapPalette) }?.asImageBitmap()
    }
    // Pre-allocated drawing primitives (zero per-frame allocations in DrawScope).
    val walkPath = remember { Path() }
    val bubbleBgPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(200, 15, 23, 42); style = Paint.Style.FILL } }
    val bubbleBorderPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f } }
    val bubbleTextPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; textSize = 24f; typeface = Typeface.MONOSPACE } }
    Canvas(modifier) {
        val pxPerM = 28f * zoom
        val cx = size.width / 2f + pan.x - (poseX * pxPerM).toFloat()
        val cy = size.height / 2f + pan.y + (poseY * pxPerM).toFloat()
        fun toPxX(xm: Double) = cx + (xm * pxPerM).toFloat()
        fun toPxY(ym: Double) = cy - (ym * pxPerM).toFloat()
        if (drawGrid) {
            drawRect(ext.canvasBg)
            val step = pxPerM.coerceAtLeast(16f)
            var x = cx % step; while (x < size.width) { val maj = round((x - cx) / step).toInt() % 5 == 0; drawLine(if (maj) ext.canvasGridMajor else ext.canvasGrid, Offset(x, 0f), Offset(x, size.height), if (maj) 1.5f else 0.8f); x += step }
            var y = cy % step; while (y < size.height) { val maj = round((cy - y) / step).toInt() % 5 == 0; drawLine(if (maj) ext.canvasGridMajor else ext.canvasGrid, Offset(0f, y), Offset(size.width, y), if (maj) 1.5f else 0.8f); y += step }
        }
        floorplanBitmap?.let { bmp ->
            val wM = bmp.width * floorplanMetersPerPx; val hM = bmp.height * floorplanMetersPerPx
            drawImage(bmp, dstOffset = IntOffset(toPxX(-wM / 2.0).roundToInt(), toPxY(hM / 2.0).roundToInt()), dstSize = IntSize((wM * pxPerM).roundToInt().coerceAtLeast(1), (hM * pxPerM).roundToInt().coerceAtLeast(1)), alpha = 0.82f)
        }
        if (grid != null && heatBmp != null) {
            val heatAlpha = if (isLiveVideoOverlay) 0.40f else 1.0f
            drawImage(heatBmp, dstOffset = IntOffset(toPxX(grid.originX).roundToInt(), toPxY(grid.originY + grid.rows * grid.cellSize).roundToInt()), dstSize = IntSize((grid.cols * grid.cellSize * pxPerM).roundToInt().coerceAtLeast(1), (grid.rows * grid.cellSize * pxPerM).roundToInt().coerceAtLeast(1)), alpha = heatAlpha)
        }
        if (path.size >= 2) {
            walkPath.reset()
            walkPath.moveTo(toPxX(path[0].xM), toPxY(path[0].yM))
            for (k in 1 until path.size) walkPath.lineTo(toPxX(path[k].xM), toPxY(path[k].yM))
            drawPath(walkPath, ext.walkPath, style = Stroke(3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        deadzones.forEach { dz -> val px = toPxX(dz.centroidX); val py = toPxY(dz.centroidY); val pt = Offset(px, py); drawCircle(ext.deadzoneStroke.copy(alpha = 0.2f), 14f, pt); drawCircle(ext.deadzoneStroke, 14f, pt, style = Stroke(2f)) }
        roamDrops.forEach { ev ->
            val pt = Offset(toPxX(ev.localX), toPxY(ev.localY))
            val col = if (ev.kind == RoamEventKind.LINK_DROP) Color(0xFFEF4444) else Color(0xFFF59E0B)
            drawCircle(col.copy(alpha = 0.28f), 12f, pt); drawCircle(col, 6f, pt); drawCircle(Color.White, 6f, pt, style = Stroke(1.5f))
        }
        photoPins.forEach { pin ->
            val px = toPxX(pin.localX); val py = toPxY(pin.localY)
            drawRect(Color(0xFF38BDF8), Offset(px - 5f, py - 5f), androidx.compose.ui.geometry.Size(10f, 10f))
            drawRect(Color.White, Offset(px - 5f, py - 5f), androidx.compose.ui.geometry.Size(10f, 10f), style = Stroke(1.5f))
        }
        val nc = drawContext.canvas.nativeCanvas
        aps.forEach { ap ->
            val px = toPxX(ap.localX); val py = toPxY(ap.localY); val pt = Offset(px, py)
            val haloColor = when {
                ap.maxRssiDbm >= -60 -> Color(0xFF22C55E)
                ap.maxRssiDbm >= -75 -> Color(0xFFFACC15)
                else -> Color(0xFFEF4444)
            }
            if (isLiveVideoOverlay) {
                val radiusPx = (ap.estimatedRangeMeters.toFloat() * pxPerM * 0.6f).coerceIn(28f, 140f)
                drawCircle(haloColor.copy(alpha = 0.36f), radiusPx, pt)
                drawCircle(haloColor.copy(alpha = 0.72f), radiusPx, pt, style = Stroke(2f))
            }
            drawCircle(if (isLiveVideoOverlay) Color.Black.copy(alpha = 0.65f) else ext.canvasBg, 9f, pt)
            drawCircle(if (isLiveVideoOverlay) haloColor else ext.apPin, 6f, pt, style = Stroke(2.5f))
            drawCircle(ext.walkPath, 2.5f, pt)
            if (isLiveVideoOverlay) {
                val ch = WifiRadioCodec.channel(ap.frequencyMhz) ?: 0
                val bandTag = when (ap.band) { RfBand.GHZ_2_4 -> "2.4G"; RfBand.GHZ_5 -> "5G"; RfBand.GHZ_6 -> "6G"; RfBand.UNKNOWN -> "?" }
                val name = ap.ssid.ifBlank { apVendors[ap.bssid] ?: ap.bssid.takeLast(5) }
                val dist = hypot(ap.localX - poseX, ap.localY - poseY)
                val label = "$name $bandTag/c$ch ${ap.maxRssiDbm}dBm ${"%.1f".format(Locale.US, dist)}m"
                val tw = bubbleTextPaint.measureText(label)
                val bx = (px - tw / 2f - 8f).coerceIn(4f, (size.width - tw - 20f).coerceAtLeast(4f))
                val by = (py - 46f).coerceAtLeast(4f)
                bubbleBorderPaint.color = haloColor.toArgb()
                nc.drawRoundRect(bx, by, bx + tw + 16f, by + 32f, 8f, 8f, bubbleBgPaint)
                nc.drawRoundRect(bx, by, bx + tw + 16f, by + 32f, 8f, 8f, bubbleBorderPaint)
                nc.drawText(label, bx + 8f, by + 23f, bubbleTextPaint)
            }
        }
        anchors.forEach { a -> val pt = Offset(toPxX(a.localX), toPxY(a.localY)); drawCircle(ext.anchorPin, 7f, pt); drawCircle(Color.White, 7f, pt, style = Stroke(2f)) }
        if (!isDiff) {
            val ux = toPxX(poseX); val uy = toPxY(poseY); val u = Offset(ux, uy)
            val tip = Offset(ux + sin(poseYawRad).toFloat() * 16f, uy - cos(poseYawRad).toFloat() * 16f)
            drawCircle(ext.walkPath, 7f, u); drawCircle(Color.White, 7f, u, style = Stroke(2f)); drawLine(Color.White, u, tip, 3f, StrokeCap.Round)
        }
    }
}

@Composable
private fun RssiScaleLegend(modifier: Modifier = Modifier) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    Surface(color = ext.hudScrim, shape = RoundedCornerShape(8.dp), border = BorderStroke(0.5.dp, ext.hudBorder), modifier = modifier) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("RSSI (dBm)", style = MaterialTheme.typography.labelSmall, color = cs.onSurface)
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Brush.horizontalGradient(listOf(Color(0xFFEF4444), Color(0xFFFACC15), Color(0xFF22C55E)))))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                Text("-90", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFFEF4444))
                Text("-67", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFFFACC15))
                Text("-35", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFF22C55E))
            }
        }
    }
}

@Composable
private fun ArCameraBackgroundPreview(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val host = remember { ArCoreLiveSurfaceBridge.Host() }
    val glView = remember {
        GLSurfaceView(ctx).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(ArCoreLiveSurfaceBridge.createCameraRenderer(ctx, host))
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
    }
    DisposableEffect(glView) {
        ArCoreLiveSurfaceBridge.attachHost(host)
        glView.onResume()
        onDispose {
            glView.onPause()
            ArCoreLiveSurfaceBridge.attachHost(null)
        }
    }
    AndroidView(factory = { glView }, modifier = modifier)
}

@Composable
private fun CameraBackgroundPreview(
    onBindPreviewSurface: (Preview.SurfaceProvider?) -> Unit,
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    val view = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    DisposableEffect(view) {
        onBindPreviewSurface(view.surfaceProvider)
        onDispose { onBindPreviewSurface(null) }
    }
    AndroidView(factory = { view }, modifier = modifier)
}

@Composable
private fun MapperBottomDock(
    state: MapperUiState, onStartOrResume: () -> Unit, onPause: () -> Unit, onStop: () -> Unit,
    onOpenGps: () -> Unit, onImportFloorplan: () -> Unit, onOpenCompare: () -> Unit, onOpenMerge: () -> Unit, onOpenExport: () -> Unit
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    Surface(color = cs.surfaceContainer, tonalElevation = 4.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val rec = state.runState == MapperRunState.RECORDING
                Button(onClick = if (rec) onPause else onStartOrResume, colors = ButtonDefaults.buttonColors(containerColor = if (rec) ext.statusWarn else cs.primary), modifier = Modifier.weight(1.4f).height(48.dp)) {
                    Icon(if (rec) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(when (state.runState) { MapperRunState.IDLE -> "Démarrer"; MapperRunState.RECORDING -> "Pause"; MapperRunState.PAUSED -> "Reprendre" }, maxLines = 1)
                }
                OutlinedButton(onClick = onStop, enabled = state.runState != MapperRunState.IDLE, modifier = Modifier.weight(1f).height(48.dp)) {
                    Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Stop", maxLines = 1)
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DockChip("Ancrer GPS (${state.anchors.size}/3)", Icons.Rounded.GpsFixed, onOpenGps)
                DockChip("Importer Plan", Icons.Rounded.Image, onImportFloorplan)
                DockChip("Diff Avant/Après", Icons.AutoMirrored.Rounded.CompareArrows, onOpenCompare)
                DockChip("AP-on-a-Stick", Icons.Rounded.Hub, onOpenMerge)
                DockChip("Exporter", Icons.Rounded.IosShare, onOpenExport)
            }
        }
    }
}

@Composable
private fun DockChip(label: String, icon: ImageVector, onClick: () -> Unit) =
    AssistChip(onClick = onClick, label = { Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }, leadingIcon = { Icon(icon, null, Modifier.size(16.dp)) }, modifier = Modifier.height(40.dp))

private fun bakeHeatmapBitmap(grid: HeatmapGrid, isDiff: Boolean, palette: HeatmapPalette): Bitmap {
    val bmp = Bitmap.createBitmap(grid.cols.coerceAtLeast(1), grid.rows.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    val px = IntArray(grid.cols * grid.rows)
    for (r in 0 until grid.rows) {
        val dst = (grid.rows - 1 - r) * grid.cols; val src = r * grid.cols
        for (c in 0 until grid.cols) { val v = grid.rssiDbm[src + c]; px[dst + c] = if (isDiff) RfColorRamp.deltaDbmToArgb(v, 195) else RfColorRamp.dbmToArgb(v.toDouble(), palette, 180) }
    }
    bmp.setPixels(px, 0, grid.cols, 0, 0, grid.cols, grid.rows)
    return bmp
}

@Composable
private fun rememberFloorplanBitmap(uriString: String?): ImageBitmap? {
    val ctx = LocalContext.current; var bmp by remember(uriString) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(uriString) {
        val u = uriString?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return@LaunchedEffect
        bmp = withContext(Dispatchers.IO) { runCatching {
            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, b) }
            var sample = 1; while (max(b.outWidth, b.outHeight) / sample > 1536) sample *= 2
            ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }?.asImageBitmap()
        }.getOrNull() }
    }
    return bmp
}
