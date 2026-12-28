package com.example.wiprober.ui.features.mapper

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.RotateRight
import androidx.compose.material.icons.rounded.Undo
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.predictive.*
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import com.example.wiprober.ui.theme.RfColorRamp
import java.util.Locale
import kotlin.math.*

enum class PredictiveSimMode(val label: String) { REAL("Réel"), SIMULATED("Simulé"), COMBINED("Combiné") }
enum class SimEditTool(val label: String) { PLACE_AP("Poser AP"), MOVE_ROTATE("Déplacer / Cône"), DRAW_WALL("Mur") }

data class PredictiveSimState(
    val mode: PredictiveSimMode = PredictiveSimMode.REAL,
    val band: RfBand = RfBand.GHZ_5,
    val selectedProfileId: String = ApCatalog.U7_LR.id,
    val selectedWallMaterial: WallMaterial = WallMaterial.BETON,
    val tool: SimEditTool = SimEditTool.PLACE_AP,
    val virtualAps: List<PlacedAp> = emptyList(),
    val walls: List<WallSegment> = emptyList(),
    val selectedApId: String? = null,
    val simResult: PredictiveResult? = null,
    val combinedGrid: HeatmapGrid? = null,
    val pathLossN: Float = 30f
)

fun mergeRealAndSimGrids(real: HeatmapGrid?, sim: HeatmapGrid?, minDbm: Float = -95f, maxDbm: Float = -30f): HeatmapGrid? {
    if (sim == null) return real
    if (real == null || real.cols == 0 || real.rows == 0) return sim
    val size = sim.cols * sim.rows; val outRssi = FloatArray(size) { Float.NaN }; val outNorm = FloatArray(size) { Float.NaN }
    val invSpan = 1f / (maxDbm - minDbm)
    for (r in 0 until sim.rows) {
        val rr = floor((sim.cellCenterY(r) - real.originY) / real.cellSize).toInt(); val rowOff = r * sim.cols
        for (c in 0 until sim.cols) {
            val idx = rowOff + c; val sv = sim.rssiDbm[idx]
            val rv = if (rr in 0 until real.rows) { val rc = floor((sim.cellCenterX(c) - real.originX) / real.cellSize).toInt(); if (rc in 0 until real.cols) real.rssiDbm[rr * real.cols + rc] else Float.NaN } else Float.NaN
            val best = when { rv.isFinite() && sv.isFinite() -> max(rv, sv); sv.isFinite() -> sv; rv.isFinite() -> rv; else -> Float.NaN }
            if (best.isFinite()) { outRssi[idx] = best; outNorm[idx] = ((best - minDbm) * invSpan).coerceIn(0f, 1f) }
        }
    }
    return HeatmapGrid(sim.cols, sim.rows, sim.cellSize, sim.originX, sim.originY, outRssi, outNorm, emptyList(), sim.version, sim.computeTimeMs)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PredictiveSimSheet(
    simState: PredictiveSimState, profiles: List<ApProfile>, realGrid: HeatmapGrid?,
    onSetMode: (PredictiveSimMode) -> Unit, onSetBand: (RfBand) -> Unit, onSelectProfile: (String) -> Unit,
    onSelectWallMaterial: (WallMaterial) -> Unit, onSelectTool: (SimEditTool) -> Unit, onSelectAp: (String?) -> Unit,
    onAddAp: (Float, Float) -> Unit, onMoveAp: (String, Float, Float) -> Unit, onRotateAp: (String, Float) -> Unit,
    onRemoveAp: (String) -> Unit, onAddWall: (WallSegment) -> Unit, onUndoWall: () -> Unit, onClearWalls: () -> Unit, onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val selectedAp = simState.virtualAps.firstOrNull { it.id == simState.selectedApId }
    val activeGrid = when (simState.mode) { PredictiveSimMode.REAL -> realGrid; PredictiveSimMode.SIMULATED -> simState.simResult?.grid; PredictiveSimMode.COMBINED -> simState.combinedGrid ?: simState.simResult?.grid ?: realGrid }
    val res = simState.simResult
    val totalPoe = res?.totalPoeWatts ?: simState.virtualAps.sumOf { it.profile.maxPoeWatts.toDouble() }.toFloat()

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = cs.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp).padding(bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) { Text("Simulation What-If", style = MaterialTheme.typography.titleMedium); TextButton(onDismiss) { Text("Fermer") } }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) { PredictiveSimMode.entries.forEach { m -> FilterChip(simState.mode == m, { onSetMode(m) }, { Text(m.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }, Modifier.weight(1f)) } }
            Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.8.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp), Arrangement.SpaceBetween) {
                    BomKpi("BORNES", "${simState.virtualAps.size}", cs.primary)
                    BomKpi("PoE", String.format(Locale.US, "%.1f W", totalPoe), ext.statusWarn)
                    BomKpi(">= -65", if (simState.virtualAps.isEmpty() || res == null) "—" else String.format(Locale.US, "%.0f%%", res.coveragePctAboveThreshold), ext.statusOk)
                    BomKpi("MURS", "${simState.walls.size}", cs.onSurfaceVariant)
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                profiles.forEach { p -> FilterChip(simState.selectedProfileId == p.id, { onSelectProfile(p.id) }, { Text("${p.name} (${p.maxPoeWatts.toInt()}W)", style = MaterialTheme.typography.labelSmall) }) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf(RfBand.GHZ_2_4 to "2.4G", RfBand.GHZ_5 to "5G", RfBand.GHZ_6 to "6G").forEach { (b, lbl) -> FilterChip(simState.band == b, { onSetBand(b) }, { Text(lbl, style = MaterialTheme.typography.labelSmall) }) }
                Spacer(Modifier.weight(1f))
                if (simState.walls.isNotEmpty()) { IconButton(onUndoWall, Modifier.size(36.dp)) { Icon(Icons.Rounded.Undo, "Annuler mur", Modifier.size(18.dp)) }; TextButton(onClearWalls) { Text("Raz", style = MaterialTheme.typography.labelSmall) } }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) { SimEditTool.entries.forEach { t -> FilterChip(simState.tool == t, { onSelectTool(t) }, { Text(t.label, style = MaterialTheme.typography.labelSmall) }) } }
            if (simState.tool == SimEditTool.DRAW_WALL) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) { WallMaterial.entries.forEach { m -> FilterChip(simState.selectedWallMaterial == m, { onSelectWallMaterial(m) }, { Text("${m.label} ${m.lossDb.toInt()}dB", style = MaterialTheme.typography.labelSmall) }) } }
            SimInteractiveCanvas(activeGrid, simState, { wx, wy, pick -> if (pick != null && simState.tool != SimEditTool.PLACE_AP) onSelectAp(pick) else if (simState.tool == SimEditTool.PLACE_AP) onAddAp(wx, wy) else onSelectAp(pick) }, onMoveAp, onAddWall, Modifier.fillMaxWidth().height(230.dp).clip(RoundedCornerShape(10.dp)).border(1.dp, ext.hudBorder, RoundedCornerShape(10.dp)))
            if (selectedAp != null) Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.8.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Text("${selectedAp.profile.name} · ${selectedAp.azimuthDeg.toInt()}°", style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = cs.primary)
                        Row { IconButton({ onRotateAp(selectedAp.id, (selectedAp.azimuthDeg + 45f) % 360f) }, Modifier.size(36.dp)) { Icon(Icons.Rounded.RotateRight, "+45°", tint = cs.primary, modifier = Modifier.size(18.dp)) }; IconButton({ onRemoveAp(selectedAp.id) }, Modifier.size(36.dp)) { Icon(Icons.Rounded.Delete, "Supprimer", tint = ext.statusError, modifier = Modifier.size(18.dp)) } }
                    }
                    Slider(selectedAp.azimuthDeg, { onRotateAp(selectedAp.id, it) }, valueRange = 0f..355f)
                }
            }
        }
    }
}

@Composable
private fun BomKpi(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = color)
    }
}

@Composable
private fun SimInteractiveCanvas(grid: HeatmapGrid?, simState: PredictiveSimState, onTapWorld: (Float, Float, String?) -> Unit, onDragMoveAp: (String, Float, Float) -> Unit, onCommitWall: (WallSegment) -> Unit, modifier: Modifier = Modifier) {
    val ext = PingLynxThemeTokens.colors; var wStart by remember { mutableStateOf<Pair<Float, Float>?>(null) }; var wEnd by remember { mutableStateOf<Pair<Float, Float>?>(null) }; var dragId by remember { mutableStateOf<String?>(null) }
    val minX = (grid?.originX ?: -10.0).toFloat(); val minY = (grid?.originY ?: -10.0).toFloat()
    val spanX = max(4f, if (grid != null && grid.cols > 0) (grid.cols * grid.cellSize).toFloat() else 20f); val spanY = max(4f, if (grid != null && grid.rows > 0) (grid.rows * grid.cellSize).toFloat() else 20f)
    Canvas(modifier.background(ext.canvasBg)
        .pointerInput(simState.tool, simState.virtualAps, minX, minY, spanX, spanY) { detectTapGestures { p -> onTapWorld(minX + (p.x / max(1f, size.width.toFloat())) * spanX, minY + (p.y / max(1f, size.height.toFloat())) * spanY, findNearestAp(simState.virtualAps, p, size.width.toFloat(), size.height.toFloat(), minX, minY, spanX, spanY)?.id) } }
        .pointerInput(simState.tool, simState.selectedWallMaterial, simState.virtualAps, minX, minY, spanX, spanY) {
            detectDragGestures(
                onDragStart = { s -> val wx = minX + (s.x / max(1f, size.width.toFloat())) * spanX; val wy = minY + (s.y / max(1f, size.height.toFloat())) * spanY; if (simState.tool == SimEditTool.DRAW_WALL) { wStart = wx to wy; wEnd = wx to wy } else dragId = findNearestAp(simState.virtualAps, s, size.width.toFloat(), size.height.toFloat(), minX, minY, spanX, spanY)?.id },
                onDrag = { ch, _ -> ch.consume(); val wx = minX + (ch.position.x / max(1f, size.width.toFloat())) * spanX; val wy = minY + (ch.position.y / max(1f, size.height.toFloat())) * spanY; if (simState.tool == SimEditTool.DRAW_WALL) wEnd = wx to wy else dragId?.let { onDragMoveAp(it, wx, wy) } },
                onDragEnd = { val s = wStart; val e = wEnd; if (simState.tool == SimEditTool.DRAW_WALL && s != null && e != null && hypot(e.first - s.first, e.second - s.second) >= 0.3f) onCommitWall(WallSegment(s.first, s.second, e.first, e.second, simState.selectedWallMaterial, source = WallSource.MANUAL)); wStart = null; wEnd = null; dragId = null },
                onDragCancel = { wStart = null; wEnd = null; dragId = null }
            )
        }
    ) {
        val sx = { x: Float -> ((x - minX) / spanX) * size.width }; val sy = { y: Float -> ((y - minY) / spanY) * size.height }
        for (i in 1..7) { drawLine(ext.canvasGrid, Offset(size.width * i / 8f, 0f), Offset(size.width * i / 8f, size.height), 1f); drawLine(ext.canvasGrid, Offset(0f, size.height * i / 8f), Offset(size.width, size.height * i / 8f), 1f) }
        if (grid != null && grid.cols > 0 && grid.rows > 0) {
            val cw = (grid.cellSize.toFloat() / spanX) * size.width + 0.6f; val ch = (grid.cellSize.toFloat() / spanY) * size.height + 0.6f
            for (r in 0 until grid.rows) { val py = sy((grid.originY + r * grid.cellSize).toFloat()); val off = r * grid.cols; for (c in 0 until grid.cols) { val v = grid.rssiDbm[off + c]; if (v.isFinite()) drawRect(RfColorRamp.dbmToColor(v.toDouble(), ext.heatmapPalette, 0.58f), Offset(sx((grid.originX + c * grid.cellSize).toFloat()), py), Size(cw, ch)) } }
        }
        simState.walls.forEach { w -> drawLine(wallColor(w.material), Offset(sx(w.x1), sy(w.y1)), Offset(sx(w.x2), sy(w.y2)), 5f) }
        wStart?.let { s -> wEnd?.let { e -> drawLine(wallColor(simState.selectedWallMaterial), Offset(sx(s.first), sy(s.second)), Offset(sx(e.first), sy(e.second)), 4f) } }
        simState.virtualAps.forEach { ap ->
            val px = sx(ap.x); val py = sy(ap.y); val sel = ap.id == simState.selectedApId
            drawCircle(if (sel) Color(0xFF00E676) else Color(0xFF22D3EE), if (sel) 11f else 8f, Offset(px, py)); drawCircle(Color.White, 3.5f, Offset(px, py))
        }
    }
}

private fun findNearestAp(aps: List<PlacedAp>, pos: Offset, w: Float, h: Float, minX: Float, minY: Float, spanX: Float, spanY: Float): PlacedAp? =
    aps.minByOrNull { hypot(((it.x - minX) / spanX) * w - pos.x, ((it.y - minY) / spanY) * h - pos.y) }
        ?.takeIf { hypot(((it.x - minX) / spanX) * w - pos.x, ((it.y - minY) / spanY) * h - pos.y) <= 44f }

private fun wallColor(mat: WallMaterial): Color = when (mat) { WallMaterial.PLACO -> Color(0xFF94A3B8); WallMaterial.BRIQUE -> Color(0xFFFB923C); WallMaterial.BETON -> Color(0xFFE2E8F0); WallMaterial.METAL_RACK -> Color(0xFFFBBF24); WallMaterial.BAC_ACIER -> Color(0xFFF87171) }
