package io.pinglynx.feature.discovery

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Pre-allocated scratch buffers eliminating per-frame GC allocations inside `Canvas.onDraw`. */
private class TopologyProjectionBuffer(initialCapacity: Int) {
    var capacity: Int = maxOf(initialCapacity, 32)
        private set
    var screenX = FloatArray(capacity)
    var screenY = FloatArray(capacity)
    var depth = FloatArray(capacity)
    var scale = FloatArray(capacity)
    var drawOrder = IntArray(capacity)

    fun ensureCapacity(count: Int) {
        if (count <= capacity) return
        val next = maxOf(count, capacity * 2, 32)
        capacity = next
        screenX = FloatArray(next); screenY = FloatArray(next)
        depth = FloatArray(next); scale = FloatArray(next); drawOrder = IntArray(next)
    }

    fun sortBackToFront(count: Int) {
        for (i in 0 until count) drawOrder[i] = i
        for (i in 1 until count) {
            val key = drawOrder[i]
            val keyDepth = depth[key]
            var j = i - 1
            while (j >= 0 && depth[drawOrder[j]] < keyDepth) {
                drawOrder[j + 1] = drawOrder[j]
                j--
            }
            drawOrder[j + 1] = key
        }
    }
}

/** Pure Compose 2D Radial / 3D Orbit topology canvas (zero heap allocations inside `onDraw`). */
@Composable
fun TopologyCanvasScreen(
    nodes: List<TopologyNodeDto>,
    mode: TopologyViewMode,
    selectedIp: String?,
    onModeChange: (TopologyViewMode) -> Unit,
    onSelectHost: (DiscoveredHostDto) -> Unit,
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var yaw by remember { mutableFloatStateOf(0.45f) }
    var pitch by remember { mutableFloatStateOf(0.62f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var zoom by remember { mutableFloatStateOf(1f) }

    val buffer = remember { TopologyProjectionBuffer(nodes.size) }
    val ringStroke = remember { Stroke(width = 1.1f) }
    val nodeStrokeNormal = remember { Stroke(width = 1.1f) }
    val nodeStrokeSelected = remember { Stroke(width = 2.4f) }
    val ringColor = remember(ext.canvasGridMajor) { ext.canvasGridMajor.copy(alpha = 0.55f) }
    val strokeNormal = remember { Color.White.copy(alpha = 0.50f) }
    val strokeSelected = remember { Color.White.copy(alpha = 0.95f) }
    val edges = remember(ext) {
        arrayOf(ext.statusOk.copy(0.30f), ext.accentCyan.copy(0.30f), ext.statusWarn.copy(0.30f), ext.statusError.copy(0.30f))
    }
    val halos = remember(ext) {
        arrayOf(ext.statusOk.copy(0.25f), ext.accentCyan.copy(0.25f), ext.statusWarn.copy(0.25f), ext.statusError.copy(0.25f))
    }
    val fills = remember(ext) { arrayOf(ext.statusOk, ext.accentCyan, ext.statusWarn, ext.statusError) }

    Column(modifier.fillMaxSize().background(cs.background)) {
        DiscoveryToolTopBar(title = "Topologie LAN 2D / 3D", onBack = onBack)
        Column(Modifier.weight(1f).fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TopologyViewMode.entries.forEach { m ->
                    FilterChip(mode == m, { onModeChange(m) }, { Text(m.label, style = MaterialTheme.typography.labelSmall) })
                }
                Spacer(Modifier.weight(1f))
                IconButton(
                    onClick = { yaw = 0.45f; pitch = 0.62f; panX = 0f; panY = 0f; zoom = 1f },
                    modifier = Modifier.size(38.dp)
                ) { Icon(Icons.Rounded.Refresh, "Réinitialiser la vue", tint = cs.onSurfaceVariant) }
            }

            Surface(
                color = ext.canvasBg, shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, ext.hudBorder), modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                if (nodes.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Lancez un scan LAN pour afficher la topologie.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                } else {
                    Canvas(
                        Modifier.fillMaxSize()
                            .pointerInput(mode) {
                                detectTransformGestures { _, pan, gestureZoom, _ ->
                                    zoom = (zoom * gestureZoom).coerceIn(0.45f, 3.0f)
                                    if (mode == TopologyViewMode.ORBIT_3D) {
                                        yaw += pan.x * 0.008f
                                        pitch = (pitch + pan.y * 0.008f).coerceIn(-1.25f, 1.35f)
                                    } else {
                                        panX += pan.x; panY += pan.y
                                    }
                                }
                            }
                            .pointerInput(nodes, mode, yaw, pitch, panX, panY, zoom) {
                                detectTapGestures { tap ->
                                    var bestIdx = -1; var bestDist = 42f
                                    val count = minOf(nodes.size, buffer.capacity)
                                    for (i in 0 until count) {
                                        val d = hypot(tap.x - buffer.screenX[i], tap.y - buffer.screenY[i])
                                        if (d < bestDist) { bestDist = d; bestIdx = i }
                                    }
                                    if (bestIdx >= 0) onSelectHost(nodes[bestIdx].host)
                                }
                            }
                    ) {
                        val count = nodes.size
                        buffer.ensureCapacity(count)
                        val cx = size.width * 0.5f + if (mode == TopologyViewMode.RADIAL_2D) panX else 0f
                        val cy = size.height * 0.5f + if (mode == TopologyViewMode.RADIAL_2D) panY else 0f
                        val baseR = minOf(size.width, size.height) * 0.42f * zoom
                        val cosY = cos(yaw); val sinY = sin(yaw); val cosP = cos(pitch); val sinP = sin(pitch)

                        for (i in 0 until count) {
                            val n = nodes[i]
                            val r = n.ringIndex / 3f
                            val x0 = if (n.isGateway) 0f else cos(n.angleRad) * r
                            val y0 = if (n.isGateway) 0f else sin(n.angleRad) * r
                            val z0 = if (mode == TopologyViewMode.ORBIT_3D) n.zOffset else 0f
                            if (mode == TopologyViewMode.RADIAL_2D) {
                                buffer.screenX[i] = cx + x0 * baseR; buffer.screenY[i] = cy + y0 * baseR
                                buffer.depth[i] = n.ringIndex.toFloat(); buffer.scale[i] = 1f
                            } else {
                                val rx = x0 * cosY - z0 * sinY
                                val rz1 = x0 * sinY + z0 * cosY
                                val ry = y0 * cosP - rz1 * sinP
                                val rz2 = y0 * sinP + rz1 * cosP
                                val persp = 2.6f / (2.6f + rz2)
                                buffer.screenX[i] = cx + rx * baseR * persp; buffer.screenY[i] = cy + ry * baseR * persp
                                buffer.depth[i] = rz2; buffer.scale[i] = persp
                            }
                        }

                        val centerOffset = Offset(cx, cy)
                        for (ring in 1..3) drawCircle(ringColor, baseR * (ring / 3f), centerOffset, style = ringStroke)
                        val gwOffset = Offset(buffer.screenX[0], buffer.screenY[0])
                        for (i in 1 until count) {
                            val idx = nodes[i].status.ordinal
                            drawLine(edges[idx], gwOffset, Offset(buffer.screenX[i], buffer.screenY[i]), 1.4f * buffer.scale[i])
                        }
                        buffer.sortBackToFront(count)
                        for (orderIdx in 0 until count) {
                            val i = buffer.drawOrder[orderIdx]
                            val n = nodes[i]
                            val idx = n.status.ordinal
                            val center = Offset(buffer.screenX[i], buffer.screenY[i])
                            val rad = (if (n.isGateway) 16f else 10f) * buffer.scale[i].coerceIn(0.65f, 1.45f)
                            val isSelected = n.host.ip == selectedIp
                            if (isSelected || n.isGateway) drawCircle(halos[idx], rad + 6f, center)
                            drawCircle(fills[idx], rad, center)
                            drawCircle(
                                color = if (isSelected) strokeSelected else strokeNormal, radius = rad,
                                center = center, style = if (isSelected) nodeStrokeSelected else nodeStrokeNormal
                            )
                        }
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TopologyLegendDot(ext.statusOk, "Connu")
                TopologyLegendDot(ext.accentCyan, "Surveillé")
                TopologyLegendDot(ext.statusWarn, "Inconnu")
                TopologyLegendDot(ext.statusError, "Hors ligne")
                Spacer(Modifier.weight(1f))
                Text("${nodes.size} nœuds", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
            }
            nodes.firstOrNull { it.host.ip == selectedIp }?.let { sel ->
                Text(
                    "${sel.label} · ${sel.host.ip} · ${sel.typeLabel}",
                    style = MonoNumericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = ext.accentCyan, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun TopologyLegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
