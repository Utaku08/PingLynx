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
import com.example.wiprober.ui.theme.RfColorRamp
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class PredictiveSimMode(val label: String) {
    REAL("Réel"), SIMULATED("Simulé"), COMBINED("Combiné")
}

enum class SimEditTool(val label: String) {
    PLACE_AP("Poser AP"), MOVE_ROTATE("Déplacer / Cône"), DRAW_WALL("Mur")
}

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

/** Zero-alloc primitive cellwise `max(real, sim)` merger projected onto [sim]'s bounds. */
fun mergeRealAndSimGrids(
    real: HeatmapGrid?,
    sim: HeatmapGrid?,
    minDbm: Float = -95f,
    maxDbm: Float = -30f
): HeatmapGrid? {
    if (sim == null) return real
    if (real == null || real.cols == 0 || real.rows == 0) return sim
    val size = sim.cols * sim.rows
    val outRssi = FloatArray(size) { Float.NaN }
    val outNorm = FloatArray(size) { Float.NaN }
    val invSpan = 1f / (maxDbm - minDbm)
    for (r in 0 until sim.rows) {
        val wy = sim.cellCenterY(r)
        val rr = floor((wy - real.originY) / real.cellSize).toInt()
        val rowOff = r * sim.cols
        for (c in 0 until sim.cols) {
            val idx = rowOff + c
            val sv = sim.rssiDbm[idx]
            val rv = if (rr in 0 until real.rows) {
                val rc = floor((sim.cellCenterX(c) - real.originX) / real.cellSize).toInt()
                if (rc in 0 until real.cols) real.rssiDbm[rr * real.cols + rc] else Float.NaN
            } else Float.NaN
            val best = when {
                rv.isFinite() && sv.isFinite() -> max(rv, sv)
                sv.isFinite() -> sv
                rv.isFinite() -> rv
                else -> Float.NaN
            }
            if (best.isFinite()) {
                outRssi[idx] = best
                outNorm[idx] = ((best - minDbm) * invSpan).coerceIn(0f, 1f)
            }
        }
    }
    return HeatmapGrid(sim.cols, sim.rows, sim.cellSize, sim.originX, sim.originY, outRssi, outNorm, emptyList(), sim.version, sim.computeTimeMs)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PredictiveSimSheet(
    simState: PredictiveSimState,
    profiles: List<ApProfile>,
    realGrid: HeatmapGrid?,
    onSetMode: (PredictiveSimMode) -> Unit,
    onSetBand: (RfBand) -> Unit,
    onSelectProfile: (String) -> Unit,
    onSelectWallMaterial: (WallMaterial) -> Unit,
    onSelectTool: (SimEditTool) -> Unit,
    onSelectAp: (String?) -> Unit,
    onAddAp: (Float, Float) -> Unit,
    onMoveAp: (String, Float, Float) -> Unit,
    onRotateAp: (String, Float) -> Unit,
    onRemoveAp: (String) -> Unit,
    onAddWall: (WallSegment) -> Unit,
    onUndoWall: () -> Unit,
    onClearWalls: () -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val selectedAp = simState.virtualAps.firstOrNull { it.id == simState.selectedApId }
    val activeGrid = when (simState.mode) {
        PredictiveSimMode.REAL -> realGrid
        PredictiveSimMode.SIMULATED -> simState.simResult?.grid
        PredictiveSimMode.COMBINED -> simState.combinedGrid ?: simState.simResult?.grid ?: realGrid
    }
    val res = simState.simResult
    val totalPoe = res?.totalPoeWatts ?: simState.virtualAps.sumOf { it.profile.maxPoeWatts.toDouble() }.toFloat()
    val covText = if (simState.virtualAps.isEmpty() || res == null) "—" else String.format(Locale.US, "%.0f%%", res.coveragePctAboveThreshold)
    val solveText = if (res == null) "—" else String.format(Locale.US, "%.1f ms", res.computeTimeMs)

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = cs.surfaceContainerLow) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp).padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("Mode Simulation (What-If)", style = MaterialTheme.typography.titleMedium, color = cs.onSurface)
                TextButton(onDismiss) { Text("Fermer") }
            }
            // Mode segmented toggle
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PredictiveSimMode.entries.forEach { m ->
                    FilterChip(
                        selected = simState.mode == m,
                        onClick = { onSetMode(m) },
                        label = { Text(m.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            // Live BOM Card
            Surface(
                color = cs.surfaceContainer,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(0.8.dp, ext.hudBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp), Arrangement.SpaceBetween) {
                    BomKpi("BORNES", "${simState.virtualAps.size}", cs.primary)
                    BomKpi("BUDGET PoE", String.format(Locale.US, "%.1f W", totalPoe), ext.statusWarn)
                    BomKpi(">= -65 dBm", covText, ext.statusOk)
                    BomKpi("SOLVE", solveText, cs.onSurfaceVariant)
                }
            }
            // AP Catalog strip + band selector
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                profiles.forEach { p ->
                    val dirTag = if (p.pattern == AntennaPattern.DIRECTIONAL) " 45°" else ""
                    FilterChip(
                        selected = simState.selectedProfileId == p.id,
                        onClick = { onSelectProfile(p.id) },
                        label = { Text("${p.name}$dirTag (${String.format(Locale.US, "%.0f", p.maxPoeWatts)}W)", style = MaterialTheme.typography.labelSmall) }
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf(RfBand.GHZ_2_4 to "2.4G", RfBand.GHZ_5 to "5G", RfBand.GHZ_6 to "6G").forEach { (b, lbl) ->
                    FilterChip(selected = simState.band == b, onClick = { onSetBand(b) }, label = { Text(lbl, style = MaterialTheme.typography.labelSmall) })
                }
                Spacer(Modifier.weight(1f))
                if (simState.walls.isNotEmpty()) {
                    IconButton(onClick = onUndoWall, modifier = Modifier.size(36.dp)) { Icon(Icons.Rounded.Undo, "Annuler mur", Modifier.size(18.dp)) }
                    TextButton(onClick = onClearWalls, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("Raz murs", style = MaterialTheme.typography.labelSmall) }
                }
            }
            // Tool chips + wall material presets
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SimEditTool.entries.forEach { t ->
                    FilterChip(selected = simState.tool == t, onClick = { onSelectTool(t) }, label = { Text(t.label, style = MaterialTheme.typography.labelSmall) })
                }
            }
            if (simState.tool == SimEditTool.DRAW_WALL) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    WallMaterial.entries.forEach { mat ->
                        FilterChip(
                            selected = simState.selectedWallMaterial == mat,
                            onClick = { onSelectWallMaterial(mat) },
                            label = { Text("${mat.label} ${mat.lossDb.toInt()}dB", style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
            }
            // Interactive What-If Canvas
            SimInteractiveCanvas(
                grid = activeGrid,
                simState = simState,
                onTapWorld = { wx, wy, pickId ->
                    when {
                        pickId != null && simState.tool != SimEditTool.PLACE_AP -> onSelectAp(pickId)
                        simState.tool == SimEditTool.PLACE_AP -> onAddAp(wx, wy)
                        else -> onSelectAp(pickId)
                    }
                },
                onDragMoveAp = onMoveAp,
                onCommitWall = onAddWall,
                modifier = Modifier.fillMaxWidth().height(240.dp).clip(RoundedCornerShape(10.dp)).border(1.dp, ext.hudBorder, RoundedCornerShape(10.dp))
            )
            // Selected AP azimuth / cone rotation & delete controls
            if (selectedAp != null) {
                Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.8.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text(
                                "${selectedAp.profile.name} · Azimut ${selectedAp.azimuthDeg.toInt()}°",
                                style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = cs.primary
                            )
                            Row {
                                IconButton({ onRotateAp(selectedAp.id, (selectedAp.azimuthDeg + 45f) % 360f) }, Modifier.size(36.dp)) {
                                    Icon(Icons.Rounded.RotateRight, "Rotation +45°", tint = cs.primary, modifier = Modifier.size(18.dp))
                                }
                                IconButton({ onRemoveAp(selectedAp.id) }, Modifier.size(36.dp)) {
                                    Icon(Icons.Rounded.Delete, "Supprimer AP", tint = ext.statusError, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                        Slider(
                            value = selectedAp.azimuthDeg,
                            onValueChange = { onRotateAp(selectedAp.id, it) },
                            valueRange = 0f..355f
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BomKpi(label: String, value: String, valueColor: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = valueColor)
    }
}

@Composable
private fun SimInteractiveCanvas(
    grid: HeatmapGrid?,
    simState: PredictiveSimState,
    onTapWorld: (Float, Float, String?) -> Unit,
    onDragMoveAp: (String, Float, Float) -> Unit,
    onCommitWall: (WallSegment) -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    var draftWallStart by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    var draftWallEnd by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    var draggingApId by remember { mutableStateOf<String?>(null) }

    val minX = (grid?.originX ?: -10.0).toFloat()
    val minY = (grid?.originY ?: -10.0).toFloat()
    val spanX = max(4f, if (grid != null && grid.cols > 0) (grid.cols * grid.cellSize).toFloat() else 20f)
    val spanY = max(4f, if (grid != null && grid.rows > 0) (grid.rows * grid.cellSize).toFloat() else 20f)

    Canvas(
        modifier = modifier
            .background(ext.canvasBg)
            .pointerInput(simState.tool, simState.virtualAps, minX, minY, spanX, spanY) {
                detectTapGestures { pos ->
                    val wx = minX + (pos.x / max(1f, size.width.toFloat())) * spanX
                    val wy = minY + (pos.y / max(1f, size.height.toFloat())) * spanY
                    val hit = findNearestAp(simState.virtualAps, pos, size.width.toFloat(), size.height.toFloat(), minX, minY, spanX, spanY)
                    onTapWorld(wx, wy, hit?.id)
                }
            }
            .pointerInput(simState.tool, simState.selectedWallMaterial, simState.virtualAps, minX, minY, spanX, spanY) {
                detectDragGestures(
                    onDragStart = { start ->
                        val wx = minX + (start.x / max(1f, size.width.toFloat())) * spanX
                        val wy = minY + (start.y / max(1f, size.height.toFloat())) * spanY
                        if (simState.tool == SimEditTool.DRAW_WALL) {
                            draftWallStart = wx to wy; draftWallEnd = wx to wy
                        } else {
                            draggingApId = findNearestAp(simState.virtualAps, start, size.width.toFloat(), size.height.toFloat(), minX, minY, spanX, spanY)?.id
                        }
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        val wx = minX + (change.position.x / max(1f, size.width.toFloat())) * spanX
                        val wy = minY + (change.position.y / max(1f, size.height.toFloat())) * spanY
                        if (simState.tool == SimEditTool.DRAW_WALL) draftWallEnd = wx to wy
                        else draggingApId?.let { id -> onDragMoveAp(id, wx, wy) }
                    },
                    onDragEnd = {
                        val s = draftWallStart; val e = draftWallEnd
                        if (simState.tool == SimEditTool.DRAW_WALL && s != null && e != null && hypot(e.first - s.first, e.second - s.second) >= 0.3f) {
                            onCommitWall(WallSegment(s.first, s.second, e.first, e.second, simState.selectedWallMaterial))
                        }
                        draftWallStart = null; draftWallEnd = null; draggingApId = null
                    },
                    onDragCancel = { draftWallStart = null; draftWallEnd = null; draggingApId = null }
                )
            }
    ) {
        val sx = { x: Float -> ((x - minX) / spanX) * size.width }
        val sy = { y: Float -> ((y - minY) / spanY) * size.height }

        // Subtle grid
        for (i in 1..7) {
            val gx = size.width * i / 8f; val gy = size.height * i / 8f
            drawLine(ext.canvasGrid, Offset(gx, 0f), Offset(gx, size.height), 1f)
            drawLine(ext.canvasGrid, Offset(0f, gy), Offset(size.width, gy), 1f)
        }
        // Heatmap cells
        if (grid != null && grid.cols > 0 && grid.rows > 0) {
            val cw = (grid.cellSize.toFloat() / spanX) * size.width + 0.6f
            val ch = (grid.cellSize.toFloat() / spanY) * size.height + 0.6f
            for (r in 0 until grid.rows) {
                val py = sy((grid.originY + r * grid.cellSize).toFloat())
                val rowOff = r * grid.cols
                for (c in 0 until grid.cols) {
                    val v = grid.rssiDbm[rowOff + c]
                    if (!v.isFinite()) continue
                    val px = sx((grid.originX + c * grid.cellSize).toFloat())
                    drawRect(RfColorRamp.dbmToColor(v.toDouble(), ext.heatmapPalette, 0.58f), Offset(px, py), Size(cw, ch))
                }
            }
        }
        // Walls
        for (w in simState.walls) {
            val col = wallColor(w.material)
            drawLine(col, Offset(sx(w.x1), sy(w.y1)), Offset(sx(w.x2), sy(w.y2)), strokeWidth = 5f)
        }
        val ds = draftWallStart; val de = draftWallEnd
        if (ds != null && de != null) {
            drawLine(wallColor(simState.selectedWallMaterial), Offset(sx(ds.first), sy(ds.second)), Offset(sx(de.first), sy(de.second)), strokeWidth = 4f)
        }
        // Virtual APs + directional 45° beam cone
        for (ap in simState.virtualAps) {
            val px = sx(ap.x); val py = sy(ap.y)
            val isSel = ap.id == simState.selectedApId
            val spec = ap.profile.radioFor(ap.band)
            if (ap.profile.pattern == AntennaPattern.DIRECTIONAL && spec != null) {
                val coneR = min(size.width, size.height) * 0.22f
                val sweep = spec.horizontalBeamwidthDeg
                val startDeg = ap.azimuthDeg - sweep * 0.5f
                drawArc(
                    color = (if (isSel) Color(0xFF00E5FF) else Color(0xFF38BDF8)).copy(alpha = 0.22f),
                    startAngle = startDeg, sweepAngle = sweep, useCenter = true,
                    topLeft = Offset(px - coneR, py - coneR), size = Size(coneR * 2f, coneR * 2f)
                )
                drawArc(
                    color = if (isSel) Color(0xFF00E5FF) else Color(0xFF38BDF8),
                    startAngle = startDeg, sweepAngle = sweep, useCenter = true,
                    topLeft = Offset(px - coneR, py - coneR), size = Size(coneR * 2f, coneR * 2f),
                    style = Stroke(width = 2f)
                )
                val rad = Math.toRadians(ap.azimuthDeg.toDouble())
                drawLine(Color(0xFF00E5FF), Offset(px, py), Offset(px + (cos(rad) * coneR).toFloat(), py + (sin(rad) * coneR).toFloat()), 2f)
            } else {
                drawCircle(Color(0xFF38BDF8).copy(alpha = 0.18f), radius = 26f, center = Offset(px, py))
            }
            drawCircle(if (isSel) Color(0xFF00E676) else Color(0xFF22D3EE), radius = if (isSel) 11f else 8f, center = Offset(px, py))
            drawCircle(Color.White, radius = 3.5f, center = Offset(px, py))
        }
    }
}

private fun findNearestAp(
    aps: List<PlacedAp>, pos: Offset, width: Float, height: Float,
    minX: Float, minY: Float, spanX: Float, spanY: Float
): PlacedAp? = aps.minByOrNull { ap ->
    val px = ((ap.x - minX) / spanX) * width
    val py = ((ap.y - minY) / spanY) * height
    hypot(px - pos.x, py - pos.y)
}?.takeIf { ap ->
    val px = ((ap.x - minX) / spanX) * width
    val py = ((ap.y - minY) / spanY) * height
    hypot(px - pos.x, py - pos.y) <= 44f
}

private fun wallColor(mat: WallMaterial): Color = when (mat) {
    WallMaterial.PLACO -> Color(0xFF94A3B8)
    WallMaterial.BRIQUE -> Color(0xFFFB923C)
    WallMaterial.BETON -> Color(0xFFE2E8F0)
    WallMaterial.METAL_RACK -> Color(0xFFFBBF24)
    WallMaterial.BAC_ACIER -> Color(0xFFF87171)
}
