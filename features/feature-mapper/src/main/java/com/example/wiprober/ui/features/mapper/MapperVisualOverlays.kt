package com.example.wiprober.ui.features.mapper

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.predictive.WallMaterial
import com.example.wiprober.engine.roaming.RoamingCapabilities
import com.example.wiprober.mapper.engine.ExportFormat
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ActiveSiteFloorChip(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    Row(
        modifier.clip(RoundedCornerShape(6.dp)).background(cs.surfaceContainerHigh).border(1.dp, ext.hudBorder, RoundedCornerShape(6.dp)).clickable(onClick = onClick).padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(Icons.Rounded.Layers, null, Modifier.size(13.dp), tint = cs.primary)
        Text(label, style = MaterialTheme.typography.labelSmall, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 116.dp))
    }
}

@Composable
internal fun RoamingMosBadge(active: Boolean, mos: Double, dropCount: Int, caps: RoamingCapabilities, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    val tone = when { !active -> cs.onSurfaceVariant; mos >= 4.0 -> ext.statusOk; mos >= 3.3 -> ext.statusWarn; else -> ext.diffLoss }
    val capTag = buildString { if (caps.dot11r) append('r'); if (caps.dot11k) append('k'); if (caps.dot11v) append('v') }
    Row(
        modifier.clip(RoundedCornerShape(6.dp)).background(tone.copy(alpha = 0.14f)).border(1.dp, tone.copy(alpha = 0.65f), RoundedCornerShape(6.dp)).clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(tone))
        Text(if (active) "MOS %.1f".format(Locale.US, mos) else "MOS --", style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = tone, maxLines = 1)
        if (dropCount > 0) Text("·${dropCount}D", style = MonoNumericStyle.copy(fontSize = 10.sp), color = ext.diffLoss, maxLines = 1)
        if (capTag.isNotEmpty()) Text(capTag, style = MonoNumericStyle.copy(fontSize = 9.sp), color = cs.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
internal fun QuickFloatingControls(
    runState: MapperRunState, undoCount: Int, activeLayer: MapperOverlayLayer,
    onPauseResume: () -> Unit, onUndo: () -> Unit, onPhotoNote: () -> Unit,
    onSelectLayer: (MapperOverlayLayer) -> Unit, modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme; val isRec = runState == MapperRunState.RECORDING
    Column(modifier, horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FloatingRailButton(if (isRec) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (isRec) "Pause" else "Reprendre", if (isRec) ext.statusWarn else cs.primary, onClick = onPauseResume)
        FloatingRailButton(Icons.AutoMirrored.Rounded.Undo, "Annuler dernier point", if (undoCount > 0) cs.onSurface else cs.onSurfaceVariant.copy(alpha = 0.45f), enabled = undoCount > 0, onClick = onUndo)
        FloatingRailButton(Icons.Rounded.AddAPhoto, "Photo ou Note", cs.primary, onClick = onPhotoNote)
        Surface(color = ext.hudScrim, shape = RoundedCornerShape(8.dp), border = BorderStroke(0.5.dp, ext.hudBorder)) {
            Column(Modifier.padding(3.dp), verticalArrangement = Arrangement.spacedBy(2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                MapperOverlayLayer.entries.forEach { layer ->
                    val sel = activeLayer == layer
                    Box(Modifier.width(56.dp).clip(RoundedCornerShape(6.dp)).background(if (sel) cs.primaryContainer else Color.Transparent).clickable { onSelectLayer(layer) }.padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                        Text(layer.label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal), color = if (sel) cs.onPrimaryContainer else cs.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun FloatingRailButton(icon: ImageVector, cd: String, tint: Color, enabled: Boolean = true, onClick: () -> Unit) {
    SmallFloatingActionButton(onClick = { if (enabled) onClick() }, containerColor = PingLynxThemeTokens.colors.hudScrim, contentColor = tint, modifier = Modifier.size(40.dp)) {
        Icon(icon, contentDescription = cd, modifier = Modifier.size(18.dp))
    }
}

@Composable
internal fun RssiScaleLegend(modifier: Modifier = Modifier) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    Surface(color = ext.hudScrim, shape = RoundedCornerShape(8.dp), border = BorderStroke(0.5.dp, ext.hudBorder), modifier = modifier) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("RSSI (dBm)", style = MaterialTheme.typography.labelSmall, color = cs.onSurface)
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Brush.horizontalGradient(listOf(Color(0xFFEF4444), Color(0xFFFACC15), Color(0xFF22C55E)))))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text("-90", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFFEF4444)); Text("-67", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFFFACC15)); Text("-35", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFF22C55E)) }
        }
    }
}

@Composable
internal fun InterferenceLegend(modifier: Modifier = Modifier) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    Surface(color = ext.hudScrim, shape = RoundedCornerShape(8.dp), border = BorderStroke(0.5.dp, ext.hudBorder), modifier = modifier) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Interférences CCI/ACI", style = MaterialTheme.typography.labelSmall, color = cs.onSurface)
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Brush.horizontalGradient(listOf(Color(0xFF22C55E), Color(0xFFFACC15), Color(0xFFEF4444)))))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text("0% Libre", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFF22C55E)); Text("100% Saturé", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFFEF4444)) }
        }
    }
}

@Composable
internal fun DiffThermiqueLegend(meanDeltaDbm: Double? = null, modifier: Modifier = Modifier) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    Surface(color = ext.hudScrim, shape = RoundedCornerShape(8.dp), border = BorderStroke(0.5.dp, ext.hudBorder), modifier = modifier) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("Diff Thermique", style = MaterialTheme.typography.labelSmall, color = cs.onSurface)
                meanDeltaDbm?.let { Text("Δ %+.1f dB".format(Locale.US, it), style = MonoNumericStyle.copy(fontSize = 10.sp), color = if (it >= 0.0) ext.diffGain else ext.diffLoss) }
            }
            Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Brush.horizontalGradient(listOf(Color(0xFFEF4444), Color(0xFF94A3B8), Color(0xFF22C55E)))))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text("-20 dB", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFFEF4444)); Text("0", style = MonoNumericStyle.copy(fontSize = 9.sp), color = cs.onSurfaceVariant); Text("+20 dB", style = MonoNumericStyle.copy(fontSize = 9.sp), color = Color(0xFF22C55E)) }
        }
    }
}

@Composable
internal fun WallToolsDialog(
    state: MapperUiState, onToggleDraw: () -> Unit, onSelectMat: (WallMaterial) -> Unit,
    onExtract: () -> Unit, onUndo: () -> Unit, onClear: () -> Unit, onDismiss: () -> Unit
) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Murs (${state.detectedWalls.size})") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onToggleDraw(); onDismiss() }, modifier = Modifier.weight(1f)) { Text(if (state.wallDrawMode) "Stop tracé" else "Tracer 2-pts") }
                OutlinedButton(onClick = onExtract, enabled = state.floorplan != null, modifier = Modifier.weight(1f)) { Text("Auto Plan") }
            }
            Text("Matériau actif", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                WallMaterial.entries.forEach { mat ->
                    val sel = state.selectedWallMaterial == mat
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(if (sel) MaterialTheme.colorScheme.primaryContainer else Color.Transparent).clickable { onSelectMat(mat) }.padding(8.dp, 6.dp), Arrangement.SpaceBetween) {
                        Text(mat.label, style = MaterialTheme.typography.bodySmall)
                        Text("${mat.lossDb.toInt()} dB", style = MonoNumericStyle.copy(fontSize = 11.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (state.detectedWalls.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onUndo) { Text("Annuler dernier") }
                TextButton(onClick = onClear) { Text("Tout effacer") }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Fermer") } })
}

@Composable
internal fun FloorplanCalibrationDialog(
    plan: ImportedFloorplan, onUpdate: (Double) -> Unit, onExtractWalls: () -> Unit, onReplacePlan: () -> Unit, onDismiss: () -> Unit
) {
    var txt by remember { mutableStateOf(plan.metersPerPixel.toString()) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Plan & Calibration") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${plan.widthPx}×${plan.heightPx} px", style = MonoNumericStyle.copy(fontSize = 11.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(txt, { txt = it }, label = { Text("Mètres par pixel") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onExtractWalls(); onDismiss() }, modifier = Modifier.weight(1f)) { Text("Extraire murs") }
                OutlinedButton(onClick = { onReplacePlan(); onDismiss() }, modifier = Modifier.weight(1f)) { Text("Changer plan") }
            }
        }
    }, confirmButton = { TextButton(onClick = { txt.toDoubleOrNull()?.let(onUpdate); onDismiss() }) { Text("Appliquer") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } })
}

@Composable
internal fun PhotoPinLightboxDialog(pin: SitePhotoPin, onDismiss: () -> Unit) {
    var bmp by remember(pin.photoPath) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(pin.photoPath) {
        val path = pin.photoPath ?: return@LaunchedEffect
        bmp = withContext(Dispatchers.IO) { runCatching { if (File(path).isFile) BitmapFactory.decodeFile(path)?.asImageBitmap() else null }.getOrNull() }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (pin.photoPath != null) "Photo de terrain" else "Note de terrain") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            bmp?.let { Image(it, contentDescription = pin.note, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp).clip(RoundedCornerShape(8.dp))) }
            if (pin.note.isNotBlank()) Text(pin.note, style = MaterialTheme.typography.bodySmall)
            Text("Local (%.2f, %.2f) · RSSI %s dBm".format(Locale.US, pin.localX, pin.localY, pin.rssi?.toString() ?: "--"), style = MonoNumericStyle.copy(fontSize = 10.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (pin.lat != null && pin.lon != null) Text("GPS %.6f, %.6f".format(Locale.US, pin.lat, pin.lon), style = MonoNumericStyle.copy(fontSize = 10.sp), color = PingLynxThemeTokens.colors.statusOk)
            pin.currentBssid?.let { Text("BSSID: $it", style = MonoNumericStyle.copy(fontSize = 10.sp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Fermer") } })
}

@Composable
internal fun SiteFloorPickerDialog(
    state: MapperUiState, onSelectProject: (SiteProject) -> Unit, onCreateProject: (String, String) -> Unit,
    onSelectFloor: (FloorSurvey) -> Unit, onCreateFloor: (String, Int, Boolean) -> Unit, onDismiss: () -> Unit
) {
    var client by remember { mutableStateOf("") }; var site by remember { mutableStateOf("") }
    var floorName by remember { mutableStateOf("") }; var levelTxt by remember { mutableStateOf("0") }; var baseline by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Sites & Étages") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.projects.take(6).forEach { p ->
                val sel = state.activeProject?.id == p.id
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(if (sel) MaterialTheme.colorScheme.primaryContainer else Color.Transparent).clickable { onSelectProject(p) }.padding(8.dp, 5.dp), Arrangement.SpaceBetween) {
                    Text(p.siteName, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(p.client, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            OutlinedTextField(site, { site = it }, label = { Text("Nouveau site") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(client, { client = it }, label = { Text("Client") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = { if (site.isNotBlank()) { onCreateProject(client, site); site = ""; client = "" } }, modifier = Modifier.fillMaxWidth()) { Text("Créer le site") }
            if (state.activeProject != null) {
                HorizontalDivider()
                state.floors.forEach { f ->
                    val sel = state.activeFloor?.id == f.id
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(if (sel) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent).clickable { onSelectFloor(f) }.padding(8.dp, 5.dp), Arrangement.SpaceBetween) {
                        Text("N${f.levelIndex} · ${f.floorName}", style = MaterialTheme.typography.bodySmall)
                        if (f.isBaseline) Text("BASE", style = MonoNumericStyle.copy(fontSize = 9.sp), color = PingLynxThemeTokens.colors.statusOk)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(floorName, { floorName = it }, label = { Text("Étage") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(levelTxt, { levelTxt = it }, label = { Text("Niv") }, singleLine = true, modifier = Modifier.width(64.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(baseline, { baseline = it }); Text("Référence", style = MaterialTheme.typography.bodySmall) }
                OutlinedButton(onClick = { if (floorName.isNotBlank()) { onCreateFloor(floorName, levelTxt.toIntOrNull() ?: 0, baseline); floorName = "" } }, modifier = Modifier.fillMaxWidth()) { Text("Ajouter l'étage") }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Fermer") } })
}

@Composable
internal fun PhotoNotePinDialog(pinCount: Int, onAddNote: (String) -> Unit, onRequestPhoto: (String) -> Unit, onDismiss: () -> Unit) {
    var note by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Photo / Note ($pinCount)") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(note, { note = it }, label = { Text("Note de terrain") }, minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth())
            Button(onClick = { onRequestPhoto(note); onDismiss() }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Rounded.CameraAlt, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Capturer Photo WebP (<150 Ko)") }
        }
    }, confirmButton = { TextButton(enabled = note.isNotBlank(), onClick = { onAddNote(note); onDismiss() }) { Text("Enregistrer note") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } })
}

@Composable
internal fun ApOnStickMergeModal(state: MapperUiState, onToggleSession: (String) -> Unit, onMerge: () -> Unit, onClearComposite: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("AP-on-a-Stick (Fusion)") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            state.compositeHeatmap?.let { c -> Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(6.dp), modifier = Modifier.fillMaxWidth()) { Row(Modifier.padding(8.dp), Arrangement.SpaceBetween) { Text("Couv. %.0f%%".format(Locale.US, c.coveragePct), style = MonoNumericStyle.copy(fontSize = 11.sp)); Text("Effacer", style = MaterialTheme.typography.labelSmall, modifier = Modifier.clickable(onClick = onClearComposite)) } } }
            if (state.savedSessions.size < 2) Text("Enregistrez au moins 2 marches mono-AP.", style = MaterialTheme.typography.bodySmall)
            else state.savedSessions.take(12).forEach { s ->
                val sel = s.sessionId in state.mergeSelectedSessionIds
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(if (sel) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent).clickable { onToggleSession(s.sessionId) }.padding(6.dp, 4.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(sel, { onToggleSession(s.sessionId) }, modifier = Modifier.size(28.dp)); Spacer(Modifier.width(6.dp)); Text(s.label, style = MaterialTheme.typography.bodySmall) }
                    Text("${s.sampleCount} pts", style = MonoNumericStyle.copy(fontSize = 10.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }, confirmButton = { Button(enabled = state.mergeSelectedSessionIds.size >= 2, onClick = { onMerge(); onDismiss() }) { Text("Fusionner (${state.mergeSelectedSessionIds.size})") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Fermer") } })
}

@Composable
internal fun GpsAnchorDialog(state: MapperUiState, onCapture: () -> Unit, onManual: (Double, Double) -> Unit, onClear: () -> Unit, onDismiss: () -> Unit) {
    var lat by remember { mutableStateOf("") }; var lon by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Ancres GPS (${state.anchors.size}/3)") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.autoGnssOrigin?.let { Text("Origine auto : %.6f, %.6f (±%.1f m)".format(Locale.US, it.anchor.latitude, it.anchor.longitude, it.accuracyMeters), style = MonoNumericStyle.copy(fontSize = 10.sp), color = PingLynxThemeTokens.colors.statusOk) }
            state.geoRmseM?.let { Text("RMSE affine : %.2f m".format(Locale.US, it), style = MonoNumericStyle.copy(fontSize = 11.sp), color = PingLynxThemeTokens.colors.statusOk) }
            Button(onClick = onCapture, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Capturer GPS actuel") }
            OutlinedTextField(lat, { lat = it }, label = { Text("Latitude") }, singleLine = true)
            OutlinedTextField(lon, { lon = it }, label = { Text("Longitude") }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { val la = lat.toDoubleOrNull(); val lo = lon.toDoubleOrNull(); if (la != null && lo != null) { onManual(la, lo); lat = ""; lon = "" } }) { Text("Ajouter") }
                if (state.anchors.isNotEmpty()) TextButton(onClick = onClear) { Text("Effacer") }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Fermer") } })
}

@Composable
internal fun CompareSessionsDialog(sessions: List<SavedSessionInfo>, onCompare: (String, String) -> Unit, onDismiss: () -> Unit) {
    var selA by remember { mutableStateOf(sessions.getOrNull(0)?.sessionId) }; var selB by remember { mutableStateOf(sessions.getOrNull(1)?.sessionId) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Comparer 2 scans") }, text = {
        if (sessions.size < 2) Text("Enregistrez au moins 2 sessions pour comparer.", style = MaterialTheme.typography.bodySmall)
        else Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            sessions.take(8).forEach { s ->
                val tag = when (s.sessionId) { selA -> "A"; selB -> "B"; else -> "·" }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable { when { selA == null -> selA = s.sessionId; selB == null && s.sessionId != selA -> selB = s.sessionId; else -> { selA = s.sessionId; selB = null } } }.padding(8.dp, 6.dp), Arrangement.SpaceBetween) {
                    Text("[$tag] ${s.label}", style = MaterialTheme.typography.bodySmall); Text("${s.sampleCount} pts", style = MonoNumericStyle.copy(fontSize = 11.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }, confirmButton = { TextButton(enabled = selA != null && selB != null, onClick = { val a = selA; val b = selB; if (a != null && b != null) onCompare(a, b); onDismiss() }) { Text("Comparer") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } })
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ExportConfirmSheet(state: MapperUiState, onToggleFormat: (ExportFormat) -> Unit, onRequestSafFolder: () -> Unit, onConfirmExport: () -> Unit, onShareLastExport: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Exporter la session (v2.0)", style = MaterialTheme.typography.titleMedium)
            val folder = state.safTreeUri?.let { Uri.parse(it).lastPathSegment ?: it } ?: "Documents/PingLynx (défaut)"
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("Dossier: $folder", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                TextButton(onClick = onRequestSafFolder) { Text("Choisir SAF") }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(ExportFormat.HTML, ExportFormat.JSON, ExportFormat.MARKDOWN, ExportFormat.GEOJSON, ExportFormat.ZIP).forEach { fmt -> FilterChip(selected = fmt in state.selectedExportFormats, onClick = { onToggleFormat(fmt) }, label = { Text(fmt.extension.uppercase(Locale.ROOT)) }) }
            }
            state.exportMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onConfirmExport, enabled = !state.isExporting, modifier = Modifier.weight(1f).height(48.dp)) { Text(if (state.isExporting) "Export…" else "Exporter") }
                if (state.lastExportResult != null) OutlinedButton(onClick = onShareLastExport, modifier = Modifier.height(48.dp)) { Text("Partager") }
            }
        }
    }
}
