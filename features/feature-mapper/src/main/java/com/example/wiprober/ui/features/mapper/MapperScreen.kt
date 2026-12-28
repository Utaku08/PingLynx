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
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.geometry.Size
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
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.core.system.safeStartActivity
import com.example.wiprober.core.ui.SafeFeatureHost
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.predictive.WallMaterial
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.engine.predictive.WallSource
import com.example.wiprober.engine.roaming.RoamDropEvent
import com.example.wiprober.engine.roaming.RoamEventKind
import com.example.wiprober.mapper.engine.*
import com.example.wiprober.mapper.engine.tracking.ArCoreLiveSurfaceBridge
import com.example.wiprober.mapper.engine.tracking.ArCoreOptionalProvider
import com.example.wiprober.mapper.engine.tracking.CameraSessionOwner
import com.example.wiprober.mapper.engine.tracking.TrackingSource
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import com.example.wiprober.ui.theme.RfColorRamp
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

@Composable
fun MapperScreen(
    state: MapperUiState,
    callbacks: MapperCallbacks,
    errorFlow: Flow<Throwable>? = null,
    apCatalogProfiles: List<com.example.wiprober.engine.predictive.ApProfile> = com.example.wiprober.engine.predictive.ApCatalog.BUILTIN_PROFILES,
    modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    val ctx = LocalContext.current
    var showGps by remember { mutableStateOf(false) }
    var showCmp by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showScale by remember { mutableStateOf(false) }
    var showWalls by remember { mutableStateOf(false) }
    var showSitePicker by remember { mutableStateOf(false) }
    var showPhotoNote by remember { mutableStateOf(false) }
    var showApMerge by remember { mutableStateOf(false) }
    var showSim by remember { mutableStateOf(false) }
    val snack = remember { SnackbarHostState() }

    var hasCam by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var pendingOk by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingDeny by remember { mutableStateOf<(() -> Unit)?>(null) }
    val camLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCam = granted
        callbacks.onCameraPermissionChanged(granted)
        val ok = pendingOk; val deny = pendingDeny
        pendingOk = null; pendingDeny = null
        if (granted) ok?.invoke() else deny?.invoke()
    }
    fun runWithCamera(onDenied: (() -> Unit)? = null, onGranted: () -> Unit) {
        if (hasCam) onGranted() else { pendingOk = onGranted; pendingDeny = onDenied; camLauncher.launch(Manifest.permission.CAMERA) }
    }
    val startAction: () -> Unit = {
        val m = state.trackingStatus.requestedMode
        if (state.runState == MapperRunState.IDLE && !hasCam && (m == TrackingMode.AUTO_AR_VIO_PDR || m == TrackingMode.NATIVE_VIO)) {
            runWithCamera(onDenied = callbacks.onStartOrResume, onGranted = callbacks.onStartOrResume)
        } else callbacks.onStartOrResume()
    }
    val toggleCam: () -> Unit = {
        if (state.backdrop == MapperBackdrop.CAMERA) callbacks.onSelectBackdrop(if (state.floorplan != null) MapperBackdrop.FLOORPLAN else MapperBackdrop.GRID)
        else runWithCamera(onGranted = { callbacks.onSelectBackdrop(MapperBackdrop.CAMERA) })
    }

    LaunchedEffect(state.toastMessage) { state.toastMessage?.let { snack.showSnackbar(it, duration = SnackbarDuration.Short); callbacks.onConsumeToast() } }

    SafeFeatureHost(featureId = "F7a:Mapper", engineState = state.engineState, errorFlow = errorFlow, onRetry = callbacks.onRetryEngine, modifier = modifier) {
        Column(Modifier.fillMaxSize().background(ext.canvasBg)) {
            MapperTopHud(
                state = state,
                onSelectBackdrop = callbacks.onSelectBackdrop,
                onSelectScanInterval = callbacks.onSelectScanInterval,
                onSelectTrackingMode = { target ->
                    if (target == TrackingMode.AUTO_AR_VIO_PDR || target == TrackingMode.NATIVE_VIO) {
                        runWithCamera(onDenied = { callbacks.onSelectTrackingMode(TrackingMode.PDR_ONLY) }, onGranted = { callbacks.onSelectTrackingMode(target); callbacks.onSelectBackdrop(MapperBackdrop.CAMERA) })
                    } else callbacks.onSelectTrackingMode(target)
                },
                onInstallArServices = {
                    ctx.safeStartActivity(ArCoreOptionalProvider.buildOptionalInstallIntent(), Intent(Intent.ACTION_VIEW, Uri.parse(ArCoreOptionalProvider.ARCORE_PLAY_WEB_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                },
                onOpenScale = { showScale = true },
                onOpenSitePicker = { showSitePicker = true },
                onToggleRoaming = callbacks.onToggleRoamingStress,
                onOpenDevOptions = { ctx.safeStartActivity(SystemPreflightEngine.developerOptionsIntent()) }
            )
            Box(Modifier.weight(1f).fillMaxWidth()) {
                state.comparison?.takeIf { state.activeLayer == MapperOverlayLayer.DIFF_DB || it.mode == CompareMode.SIDE_BY_SIDE }?.let {
                    ComparisonViewport(it, callbacks.onSetCompareMode, callbacks.onCloseComparison)
                } ?: MapperCanvasViewport(
                    state = state, hasCam = hasCam,
                    onRequestCamera = { runWithCamera(onGranted = { callbacks.onSelectBackdrop(MapperBackdrop.CAMERA) }) },
                    onToggleCameraBackdrop = toggleCam,
                    onBindPreviewSurface = callbacks.onBindPreviewSurface,
                    onTapPhotoPin = callbacks.onSelectPhotoPin,
                    onAddManualWall = callbacks.onAddManualWall
                )
                QuickFloatingControls(
                    runState = state.runState, undoCount = state.undoCount, activeLayer = state.activeLayer,
                    onPauseResume = { if (state.runState == MapperRunState.RECORDING) callbacks.onPause() else startAction() },
                    onUndo = callbacks.onUndoLastPoint, onPhotoNote = { showPhotoNote = true },
                    onSelectLayer = callbacks.onSelectLayer,
                    modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 10.dp, bottom = 12.dp)
                )
                Column(Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(start = 10.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        SmallFloatingActionButton(onClick = callbacks.onOpenEsxProjects, containerColor = ext.hudScrim, contentColor = MaterialTheme.colorScheme.secondary) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = "Projets .esx", modifier = Modifier.size(18.dp))
                        }
                        SmallFloatingActionButton(onClick = callbacks.onOpenExportBundle, containerColor = ext.hudScrim, contentColor = MaterialTheme.colorScheme.primary) {
                            Icon(Icons.Rounded.PictureAsPdf, contentDescription = "Export PDF / ZIP", modifier = Modifier.size(18.dp))
                        }
                    }
                    when {
                        state.activeLayer == MapperOverlayLayer.DIFF_DB && state.comparison != null -> DiffThermiqueLegend(state.comparison.meanDeltaDbm, Modifier.width(196.dp))
                        state.activeLayer == MapperOverlayLayer.INTERFERENCE -> InterferenceLegend(Modifier.width(184.dp))
                        state.activeLayer == MapperOverlayLayer.RSSI && (state.heatmapGrid != null || state.sampleCount > 0L) -> RssiScaleLegend(Modifier.width(184.dp))
                    }
                }
            }
            MapperBottomDock(state, startAction, callbacks.onPause, callbacks.onStop, { showGps = true }, { if (state.floorplan != null) showScale = true else callbacks.onRequestFloorplanImport() }, { showWalls = true }, { showSim = true }, { callbacks.onRefreshSessions(); showCmp = true }, { callbacks.onRefreshSessions(); showApMerge = true }, { showExport = true })
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = 128.dp))
    }

    if (showGps) GpsAnchorDialog(state, callbacks.onCaptureGpsAnchor, callbacks.onAddManualGpsAnchor, callbacks.onClearAnchors) { showGps = false }
    if (showCmp) CompareSessionsDialog(state.savedSessions, callbacks.onCompareSessions) { showCmp = false; if (state.comparison == null && state.activeLayer == MapperOverlayLayer.DIFF_DB) callbacks.onCloseComparison() }
    if (showScale && state.floorplan != null) FloorplanCalibrationDialog(state.floorplan, callbacks.onUpdateFloorplanScale, callbacks.onExtractFloorplanWalls, callbacks.onRequestFloorplanImport) { showScale = false }
    if (showWalls) WallToolsDialog(state, callbacks.onToggleWallDrawMode, callbacks.onSelectWallMaterial, callbacks.onExtractFloorplanWalls, callbacks.onUndoWall, callbacks.onClearWalls) { showWalls = false }
    if (showSitePicker) SiteFloorPickerDialog(state, callbacks.onSelectProject, callbacks.onCreateProject, callbacks.onSelectFloor, callbacks.onCreateFloor) { showSitePicker = false }
    if (showPhotoNote) PhotoNotePinDialog(state.photoPins.size, callbacks.onAddTextNotePin, callbacks.onRequestPhotoPin) { showPhotoNote = false }
    if (showApMerge) ApOnStickMergeModal(state, callbacks.onToggleMergeSession, callbacks.onMergeApSurveys, callbacks.onClearCompositeHeatmap) { showApMerge = false }
    if (showExport) ExportConfirmSheet(state, callbacks.onToggleExportFormat, callbacks.onRequestSafFolder, callbacks.onConfirmExport, callbacks.onShareLastExport) { showExport = false }
    state.selectedPhotoPin?.let { pin -> PhotoPinLightboxDialog(pin) { callbacks.onSelectPhotoPin(null) } }
    if (showSim) PredictiveSimSheet(
        simState = state.predictiveSim, profiles = apCatalogProfiles, realGrid = state.heatmapGrid,
        onSetMode = callbacks.onSetSimMode, onSetBand = callbacks.onSetSimBand, onSelectProfile = callbacks.onSelectSimProfile,
        onSelectWallMaterial = callbacks.onSelectSimWallMaterial, onSelectTool = callbacks.onSelectSimTool,
        onSelectAp = callbacks.onSelectVirtualAp, onAddAp = callbacks.onAddVirtualAp, onMoveAp = callbacks.onMoveVirtualAp,
        onRotateAp = callbacks.onRotateVirtualAp, onRemoveAp = callbacks.onRemoveVirtualAp,
        onAddWall = callbacks.onAddManualWall, onUndoWall = callbacks.onUndoSimWall, onClearWalls = callbacks.onClearWalls,
        onDismiss = { showSim = false }
    )
}

@Composable
private fun MapperTopHud(
    state: MapperUiState, onSelectBackdrop: (MapperBackdrop) -> Unit, onSelectScanInterval: (Long) -> Unit,
    onSelectTrackingMode: (TrackingMode) -> Unit, onInstallArServices: () -> Unit, onOpenScale: () -> Unit,
    onOpenSitePicker: () -> Unit, onToggleRoaming: () -> Unit, onOpenDevOptions: () -> Unit
) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme; val ts = state.trackingStatus
    val engCol = when (state.trackingSource) { TrackingSource.ARCORE -> ext.statusOk; TrackingSource.NATIVE_VIO -> cs.primary; TrackingSource.GPS -> ext.anchorPin; TrackingSource.PDR -> ext.statusWarn }
    Surface(color = ext.hudScrim, tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ActiveSiteFloorChip(state.siteFloorLabel, onOpenSitePicker)
                val gpsTxt = when {
                    state.coordinateSource == CoordinateSource.AFFINE_GPS -> "GPS Affine ${state.anchors.size}/3"
                    state.autoGnssOrigin != null -> "GNSS ±${"%.1f".format(Locale.US, state.autoGnssOrigin.accuracyMeters)}m"
                    else -> "Local"
                }
                Text(gpsTxt, style = MonoNumericStyle.copy(fontSize = 9.sp), color = if (state.coordinateSource != CoordinateSource.LOCAL_METRIC) ext.statusOk else cs.onSurfaceVariant, maxLines = 1)
                Spacer(Modifier.weight(1f))
                RoamingMosBadge(state.roamingActive, state.voipMos, state.roamDropCount, state.roamingCaps, onToggleRoaming)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val fpsTxt = if (ts.activeFps > 0.5f) " ${ts.activeFps.roundToInt()}fps" else ""
                Box(Modifier.clip(RoundedCornerShape(6.dp)).background(engCol.copy(alpha = 0.18f)).border(1.dp, engCol, RoundedCornerShape(6.dp)).padding(horizontal = 7.dp, vertical = 2.dp)) {
                    Text("${ts.label}$fpsTxt", style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = engCol, maxLines = 1)
                }
                HudMetric("%.1fm".format(Locale.US, state.distanceM), cs.onSurface)
                HudMetric("${state.steps}p", cs.onSurfaceVariant)
                HudMetric("${state.sampleCount}pts", cs.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                val wc = state.liveWifiDbm?.let { RfColorRamp.dbmToColor(it.toDouble(), ext.heatmapPalette) } ?: cs.onSurfaceVariant
                HudMetric(state.liveWifiDbm?.let { "${state.liveWifiSsid?.take(9)?.plus(" ").orEmpty()}$it dBm" } ?: "Wi-Fi --", wc)
                val fc = if (state.isOsScanThrottled) ext.statusWarn else ext.statusOk
                Box(Modifier.clip(RoundedCornerShape(4.dp)).background(fc.copy(alpha = 0.18f)).border(0.8.dp, fc, RoundedCornerShape(4.dp)).clickable(enabled = state.isOsScanThrottled, onClick = onOpenDevOptions).padding(horizontal = 5.dp, vertical = 2.dp)) {
                    Text(if (state.isOsScanThrottled) "CACHE OS" else "LIVE", style = MonoNumericStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold), color = fc, maxLines = 1)
                }
            }
            if (ts.arCoreReason != null || ts.canInstallArServices) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ts.arCoreReason?.let { Text(it, style = MonoNumericStyle.copy(fontSize = 10.sp), color = ext.statusWarn, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)) }
                    if (ts.canInstallArServices) Box(Modifier.clip(RoundedCornerShape(6.dp)).background(cs.primaryContainer).clickable(onClick = onInstallArServices).padding(horizontal = 8.dp, vertical = 3.dp)) { Text("Installer AR", style = MaterialTheme.typography.labelSmall, color = cs.onPrimaryContainer) }
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                ModeChip("ARCore", ts.requestedMode == TrackingMode.AUTO_AR_VIO_PDR) { onSelectTrackingMode(TrackingMode.AUTO_AR_VIO_PDR) }
                ModeChip("VIO", ts.requestedMode == TrackingMode.NATIVE_VIO) { onSelectTrackingMode(TrackingMode.NATIVE_VIO) }
                ModeChip("Plan", state.backdrop != MapperBackdrop.CAMERA) { onSelectBackdrop(if (state.backdrop == MapperBackdrop.GRID && state.floorplan != null) MapperBackdrop.FLOORPLAN else MapperBackdrop.GRID) }
                ModeChip("PDR", ts.requestedMode == TrackingMode.PDR_ONLY) { onSelectTrackingMode(TrackingMode.PDR_ONLY) }
                if (state.floorplan != null && state.backdrop == MapperBackdrop.FLOORPLAN) {
                    Text("%.3fm/px".format(Locale.US, state.floorplan.metersPerPixel), style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.primary, modifier = Modifier.clip(RoundedCornerShape(4.dp)).clickable(onClick = onOpenScale).padding(horizontal = 4.dp, vertical = 2.dp))
                }
                VerticalDivider(Modifier.height(16.dp), color = ext.hudBorder)
                QUICK_SCAN_INTERVALS_MS.forEach { ms ->
                    val lbl = if (ms < 1_000L) "${ms}ms" else "${if (ms % 1_000L == 0L) (ms / 1_000L).toString() else "%.1f".format(Locale.US, ms / 1_000.0)}s"
                    ModeChip(lbl, state.scanIntervalMs == ms) { onSelectScanInterval(ms) }
                }
            }
        }
    }
    HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
}

@Composable
private fun ModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    Box(Modifier.clip(RoundedCornerShape(6.dp)).background(if (selected) cs.primaryContainer else cs.surfaceContainerHigh).border(1.dp, if (selected) cs.primary else ext.hudBorder, RoundedCornerShape(6.dp)).clickable(onClick = onClick).padding(horizontal = 7.dp, vertical = 3.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = if (selected) cs.onPrimaryContainer else cs.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun HudMetric(text: String, color: Color) = Text(text, style = MonoNumericStyle.copy(fontSize = 11.sp), color = color, maxLines = 1, softWrap = false)

@Composable
private fun MapperCanvasViewport(
    state: MapperUiState, hasCam: Boolean, onRequestCamera: () -> Unit, onToggleCameraBackdrop: () -> Unit,
    onBindPreviewSurface: (Preview.SurfaceProvider?) -> Unit, onTapPhotoPin: (SitePhotoPin?) -> Unit, onAddManualWall: (WallSegment) -> Unit
) {
    val ext = PingLynxThemeTokens.colors
    var pan by remember { mutableStateOf(Offset.Zero) }; var zoom by remember { mutableFloatStateOf(1f) }
    var wallDraftStart by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    val floorBmp = rememberFloorplanBitmap(state.floorplan?.uriString.takeIf { state.backdrop == MapperBackdrop.FLOORPLAN })
    val activeGrid = when (state.activeLayer) {
        MapperOverlayLayer.DIFF_DB -> state.comparison?.diffGrid
        MapperOverlayLayer.INTERFERENCE -> state.interferenceGrid
        else -> state.compositeHeatmap?.compositeGrid ?: state.heatmapGrid
    }
    val arOwns = state.cameraOwner == CameraSessionOwner.ARCORE || state.trackingSource == TrackingSource.ARCORE
    val showVideo = state.backdrop == MapperBackdrop.CAMERA && hasCam
    Box(Modifier.fillMaxSize()
        .pointerInput(Unit) { detectTransformGestures { _, p, z, _ -> zoom = (zoom * z).coerceIn(0.4f, 6f); pan += p } }
        .pointerInput(state.wallDrawMode, state.selectedWallMaterial, state.photoPins, pan, zoom, state.pose.xM, state.pose.yM) {
            detectTapGestures { tap ->
                val pxPerM = 28f * zoom
                val cx = size.width / 2f + pan.x - (state.pose.xM * pxPerM).toFloat()
                val cy = size.height / 2f + pan.y + (state.pose.yM * pxPerM).toFloat()
                val wx = ((tap.x - cx) / pxPerM).toDouble(); val wy = ((cy - tap.y) / pxPerM).toDouble()
                if (state.wallDrawMode) {
                    val start = wallDraftStart
                    if (start == null) wallDraftStart = wx to wy
                    else { onAddManualWall(WallSegment(start.first.toFloat(), start.second.toFloat(), wx.toFloat(), wy.toFloat(), state.selectedWallMaterial, source = WallSource.MANUAL)); wallDraftStart = null }
                } else {
                    val hitPin = state.photoPins.firstOrNull { hypot(cx + (it.localX * pxPerM) - tap.x, cy - (it.localY * pxPerM) - tap.y) <= 28f }
                    if (hitPin != null) onTapPhotoPin(hitPin)
                }
            }
        }
    ) {
        if (showVideo && arOwns) ArCameraBackgroundPreview(Modifier.fillMaxSize())
        if (showVideo && !arOwns) CameraBackgroundPreview(onBindPreviewSurface, Modifier.fillMaxSize())
        HeatmapCanvas(
            grid = activeGrid, isDiff = state.activeLayer == MapperOverlayLayer.DIFF_DB, drawGrid = !showVideo, isLiveVideoOverlay = showVideo,
            apVendors = state.liveApVendors, floorplanBitmap = floorBmp, floorplanMetersPerPx = state.floorplan?.metersPerPixel ?: 0.05,
            path = state.path, aps = state.estimatedAps, walls = state.detectedWalls, deadzones = state.deadzones, anchors = state.anchors,
            photoPins = state.photoPins, roamDrops = if (state.activeLayer == MapperOverlayLayer.ROAM_DROPS || state.roamDropCount > 0) state.roamDropEvents else emptyList(),
            poseX = state.pose.xM, poseY = state.pose.yM, poseYawRad = state.pose.yawRad, pan = pan, zoom = zoom, modifier = Modifier.fillMaxSize()
        )
        Row(Modifier.align(Alignment.TopStart).padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallFloatingActionButton(onClick = onToggleCameraBackdrop, containerColor = if (state.backdrop == MapperBackdrop.CAMERA) MaterialTheme.colorScheme.primaryContainer else ext.hudScrim, contentColor = MaterialTheme.colorScheme.primary) {
                Icon(if (state.backdrop == MapperBackdrop.CAMERA) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff, contentDescription = "Aperçu caméra AR/VIO", modifier = Modifier.size(18.dp))
            }
            if (state.wallDrawMode) Surface(color = ext.statusWarn.copy(alpha = 0.9f), shape = RoundedCornerShape(6.dp)) {
                Text(if (wallDraftStart == null) "Mur: 1er point" else "Mur: 2e point", style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = Color.Black, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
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
            Box(Modifier.weight(1f).fillMaxHeight().border(0.5.dp, ext.hudBorder)) { HeatmapCanvas(cmp.gridA, false, true, modifier = Modifier.fillMaxSize()); Text("A · ${cmp.sessionA.label}", style = MaterialTheme.typography.labelSmall, color = cs.onSurface, modifier = Modifier.background(ext.hudScrim).padding(4.dp)) }
            Box(Modifier.weight(1f).fillMaxHeight().border(0.5.dp, ext.hudBorder)) { HeatmapCanvas(cmp.gridB, false, true, modifier = Modifier.fillMaxSize()); Text("B · ${cmp.sessionB.label}", style = MaterialTheme.typography.labelSmall, color = cs.onSurface, modifier = Modifier.background(ext.hudScrim).padding(4.dp)) }
        } else Box(Modifier.weight(1f).fillMaxWidth()) { HeatmapCanvas(cmp.diffGrid, true, true, modifier = Modifier.fillMaxSize()) }
    }
}

@Composable
private fun HeatmapCanvas(
    grid: HeatmapGrid?, isDiff: Boolean, drawGrid: Boolean, isLiveVideoOverlay: Boolean = false,
    apVendors: Map<String, String> = emptyMap(), floorplanBitmap: ImageBitmap? = null, floorplanMetersPerPx: Double = 0.05,
    path: List<MapperPathPoint> = emptyList(), aps: List<EstimatedApLocation> = emptyList(), walls: List<WallSegment> = emptyList(),
    deadzones: List<DeadzoneCluster> = emptyList(), anchors: List<GeoAnchor> = emptyList(), photoPins: List<SitePhotoPin> = emptyList(),
    roamDrops: List<RoamDropEvent> = emptyList(), poseX: Double = 0.0, poseY: Double = 0.0, poseYawRad: Double = 0.0,
    pan: Offset = Offset.Zero, zoom: Float = 1f, modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    val heatBmp = remember(grid?.version, grid?.cols, grid?.rows, isDiff, ext.heatmapPalette) { grid?.let { bakeHeatmapBitmap(it, isDiff, ext.heatmapPalette) }?.asImageBitmap() }
    val walkPath = remember { Path() }
    val bgPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(200, 15, 23, 42); style = Paint.Style.FILL } }
    val bdPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f } }
    val txPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; textSize = 24f; typeface = Typeface.MONOSPACE } }
    Canvas(modifier) {
        val pxPerM = 28f * zoom
        val cx = size.width / 2f + pan.x - (poseX * pxPerM).toFloat()
        val cy = size.height / 2f + pan.y + (poseY * pxPerM).toFloat()
        fun tx(xm: Double) = cx + (xm * pxPerM).toFloat()
        fun ty(ym: Double) = cy - (ym * pxPerM).toFloat()
        if (drawGrid) {
            drawRect(ext.canvasBg); val step = pxPerM.coerceAtLeast(16f)
            var x = cx % step; while (x < size.width) { val maj = round((x - cx) / step).toInt() % 5 == 0; drawLine(if (maj) ext.canvasGridMajor else ext.canvasGrid, Offset(x, 0f), Offset(x, size.height), if (maj) 1.5f else 0.8f); x += step }
            var y = cy % step; while (y < size.height) { val maj = round((cy - y) / step).toInt() % 5 == 0; drawLine(if (maj) ext.canvasGridMajor else ext.canvasGrid, Offset(0f, y), Offset(size.width, y), if (maj) 1.5f else 0.8f); y += step }
        }
        floorplanBitmap?.let { bmp -> val wM = bmp.width * floorplanMetersPerPx; val hM = bmp.height * floorplanMetersPerPx; drawImage(bmp, dstOffset = IntOffset(tx(-wM / 2.0).roundToInt(), ty(hM / 2.0).roundToInt()), dstSize = IntSize((wM * pxPerM).roundToInt().coerceAtLeast(1), (hM * pxPerM).roundToInt().coerceAtLeast(1)), alpha = 0.82f) }
        if (grid != null && heatBmp != null) drawImage(heatBmp, dstOffset = IntOffset(tx(grid.originX).roundToInt(), ty(grid.originY + grid.rows * grid.cellSize).roundToInt()), dstSize = IntSize((grid.cols * grid.cellSize * pxPerM).roundToInt().coerceAtLeast(1), (grid.rows * grid.cellSize * pxPerM).roundToInt().coerceAtLeast(1)), alpha = if (isLiveVideoOverlay) 0.40f else 1.0f)
        walls.forEach { w -> val col = when (w.material) { WallMaterial.PLACO -> Color(0xFF94A3B8); WallMaterial.BRIQUE -> Color(0xFFFB923C); WallMaterial.BETON -> Color(0xFFE2E8F0); WallMaterial.METAL_RACK -> Color(0xFFFBBF24); WallMaterial.BAC_ACIER -> Color(0xFFF87171) }; drawLine(col, Offset(tx(w.x1.toDouble()), ty(w.y1.toDouble())), Offset(tx(w.x2.toDouble()), ty(w.y2.toDouble())), strokeWidth = 4.5f, cap = StrokeCap.Round) }
        if (path.size >= 2) { walkPath.reset(); walkPath.moveTo(tx(path[0].xM), ty(path[0].yM)); for (k in 1 until path.size) walkPath.lineTo(tx(path[k].xM), ty(path[k].yM)); drawPath(walkPath, ext.walkPath, style = Stroke(3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
        deadzones.forEach { dz -> val pt = Offset(tx(dz.centroidX), ty(dz.centroidY)); drawCircle(ext.deadzoneStroke.copy(alpha = 0.2f), 14f, pt); drawCircle(ext.deadzoneStroke, 14f, pt, style = Stroke(2f)) }
        roamDrops.forEach { ev -> val pt = Offset(tx(ev.localX), ty(ev.localY)); val col = if (ev.kind == RoamEventKind.LINK_DROP) Color(0xFFEF4444) else Color(0xFFF59E0B); drawCircle(col, 6f, pt); drawCircle(Color.White, 6f, pt, style = Stroke(1.5f)) }
        photoPins.forEach { pin -> val px = tx(pin.localX); val py = ty(pin.localY); drawRect(Color(0xFF38BDF8), Offset(px - 6f, py - 6f), Size(12f, 12f)); drawRect(Color.White, Offset(px - 6f, py - 6f), Size(12f, 12f), style = Stroke(1.5f)) }
        val nc = drawContext.canvas.nativeCanvas
        aps.forEach { ap ->
            val px = tx(ap.localX); val py = ty(ap.localY); val pt = Offset(px, py)
            val hc = when { ap.maxRssiDbm >= -60 -> Color(0xFF22C55E); ap.maxRssiDbm >= -75 -> Color(0xFFFACC15); else -> Color(0xFFEF4444) }
            if (isLiveVideoOverlay) { val rPx = (ap.estimatedRangeMeters.toFloat() * pxPerM * 0.6f).coerceIn(28f, 140f); drawCircle(hc.copy(alpha = 0.36f), rPx, pt); drawCircle(hc.copy(alpha = 0.72f), rPx, pt, style = Stroke(2f)) }
            drawCircle(if (isLiveVideoOverlay) Color.Black.copy(alpha = 0.65f) else ext.canvasBg, 9f, pt); drawCircle(if (isLiveVideoOverlay) hc else ext.apPin, 6f, pt, style = Stroke(2.5f)); drawCircle(ext.walkPath, 2.5f, pt)
            if (isLiveVideoOverlay) {
                val ch = WifiRadioCodec.channel(ap.frequencyMhz) ?: 0; val lbl = "${ap.ssid.ifBlank { apVendors[ap.bssid] ?: ap.bssid.takeLast(5) }} c$ch ${ap.maxRssiDbm}dBm ${"%.1f".format(Locale.US, hypot(ap.localX - poseX, ap.localY - poseY))}m"
                val tw = txPaint.measureText(lbl); val bx = (px - tw / 2f - 8f).coerceIn(4f, (size.width - tw - 20f).coerceAtLeast(4f)); val by = (py - 46f).coerceAtLeast(4f)
                bdPaint.color = hc.toArgb(); nc.drawRoundRect(bx, by, bx + tw + 16f, by + 32f, 8f, 8f, bgPaint); nc.drawRoundRect(bx, by, bx + tw + 16f, by + 32f, 8f, 8f, bdPaint); nc.drawText(lbl, bx + 8f, by + 23f, txPaint)
            }
        }
        anchors.forEach { a -> val pt = Offset(tx(a.localX), ty(a.localY)); drawCircle(ext.anchorPin, 7f, pt); drawCircle(Color.White, 7f, pt, style = Stroke(2f)) }
        if (!isDiff) { val ux = tx(poseX); val uy = ty(poseY); val u = Offset(ux, uy); drawCircle(ext.walkPath, 7f, u); drawCircle(Color.White, 7f, u, style = Stroke(2f)); drawLine(Color.White, u, Offset(ux + sin(poseYawRad).toFloat() * 16f, uy - cos(poseYawRad).toFloat() * 16f), 3f, StrokeCap.Round) }
    }
}

@Composable
private fun ArCameraBackgroundPreview(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current; val host = remember { ArCoreLiveSurfaceBridge.Host() }
    val glView = remember { GLSurfaceView(ctx).apply { preserveEGLContextOnPause = true; setEGLContextClientVersion(2); setEGLConfigChooser(8, 8, 8, 8, 16, 0); setRenderer(ArCoreLiveSurfaceBridge.createCameraRenderer(ctx, host)); renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY } }
    DisposableEffect(glView) { ArCoreLiveSurfaceBridge.attachHost(host); glView.onResume(); onDispose { glView.onPause(); ArCoreLiveSurfaceBridge.attachHost(null) } }
    AndroidView(factory = { glView }, modifier = modifier)
}

@Composable
private fun CameraBackgroundPreview(onBindPreviewSurface: (Preview.SurfaceProvider?) -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current; val view = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    DisposableEffect(view) { onBindPreviewSurface(view.surfaceProvider); onDispose { onBindPreviewSurface(null) } }
    AndroidView(factory = { view }, modifier = modifier)
}

@Composable
private fun MapperBottomDock(
    state: MapperUiState, onStartOrResume: () -> Unit, onPause: () -> Unit, onStop: () -> Unit,
    onOpenGps: () -> Unit, onOpenPlan: () -> Unit, onOpenWalls: () -> Unit, onOpenSim: () -> Unit,
    onOpenCompare: () -> Unit, onOpenMerge: () -> Unit, onOpenExport: () -> Unit
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    Surface(color = cs.surfaceContainer, tonalElevation = 4.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val rec = state.runState == MapperRunState.RECORDING
                Button(onClick = if (rec) onPause else onStartOrResume, colors = ButtonDefaults.buttonColors(containerColor = if (rec) ext.statusWarn else cs.primary), modifier = Modifier.weight(1.4f).height(48.dp)) {
                    Icon(if (rec) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                    Text(when (state.runState) { MapperRunState.IDLE -> "Démarrer"; MapperRunState.RECORDING -> "Pause"; MapperRunState.PAUSED -> "Reprendre" }, maxLines = 1)
                }
                OutlinedButton(onClick = onStop, enabled = state.runState != MapperRunState.IDLE, modifier = Modifier.weight(1f).height(48.dp)) {
                    Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Stop", maxLines = 1)
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DockChip("GPS (${state.anchors.size}/3)", Icons.Rounded.GpsFixed, onOpenGps)
                DockChip(if (state.floorplan != null) "Plan / Calib" else "Plan", Icons.Rounded.Image, onOpenPlan)
                DockChip("Murs (${state.detectedWalls.size})", Icons.Rounded.BorderAll, onOpenWalls)
                DockChip("What-If", Icons.Rounded.AutoFixHigh, onOpenSim)
                DockChip("AP-on-a-Stick", Icons.Rounded.Hub, onOpenMerge)
                DockChip("Diff", Icons.AutoMirrored.Rounded.CompareArrows, onOpenCompare)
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
    bmp.setPixels(px, 0, grid.cols, 0, 0, grid.cols, grid.rows); return bmp
}

@Composable
private fun rememberFloorplanBitmap(uriString: String?): ImageBitmap? {
    val ctx = LocalContext.current; var bmp by remember(uriString) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(uriString) {
        val u = uriString?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return@LaunchedEffect
        bmp = withContext(Dispatchers.IO) { runCatching {
            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }; ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, b) }
            var sample = 1; while (max(b.outWidth, b.outHeight) / sample > 1536) sample *= 2
            ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }?.asImageBitmap()
        }.getOrNull() }
    }
    return bmp
}
