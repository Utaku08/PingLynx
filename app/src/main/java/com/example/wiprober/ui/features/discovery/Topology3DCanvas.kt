package com.example.wiprober.ui.features.discovery

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import com.example.wiprober.data.db.KnownDevice
import com.example.wiprober.data.db.KnownDeviceTrust
import com.example.wiprober.engine.network.DeviceCategory
import com.example.wiprober.engine.network.DeviceClassifierEngine
import com.example.wiprober.engine.network.DiscoveredLanHost
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Display mode for [Topology3DCanvas]. */
enum class TopologyViewMode(val label: String) {
    RADIAL_2D("2D Radial"),
    ORBIT_3D("3D Orbit")
}

/** Visual status color bucket for topology nodes. */
enum class TopologyNodeStatus(val label: String) {
    TRUSTED("Connu"),
    WATCHED("Surveillé"),
    UNKNOWN("Inconnu"),
    OFFLINE("Hors ligne")
}

/** Immutable node model placed on concentric category rings around the gateway core. */
data class TopologyNode(
    val host: DiscoveredLanHost,
    val label: String,
    val typeLabel: String,
    val category: DeviceCategory,
    val status: TopologyNodeStatus,
    val isGateway: Boolean,
    val ringIndex: Int,
    val angleRad: Float,
    val zOffset: Float
)

/** Pre-allocated scratch buffers preventing per-frame GC churn during pan/zoom/orbit. */
private class TopologyProjectionBuffer(maxNodes: Int) {
    var capacity: Int = maxNodes
    var screenX = FloatArray(maxNodes)
    var screenY = FloatArray(maxNodes)
    var depth = FloatArray(maxNodes)
    var scale = FloatArray(maxNodes)
    var drawOrder = IntArray(maxNodes)

    fun ensureCapacity(n: Int) {
        if (n <= capacity) return
        val next = maxOf(n, capacity * 2, 32)
        capacity = next
        screenX = FloatArray(next)
        screenY = FloatArray(next)
        depth = FloatArray(next)
        scale = FloatArray(next)
        drawOrder = IntArray(next)
    }

    fun sortBackToFront(count: Int) {
        for (i in 0 until count) drawOrder[i] = i
        // Insertion sort (zero-alloc, fast for typical LANs <= 256 nodes).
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

/** Builds grouped category-ring topology nodes from discovered LAN hosts and optional trust history. */
fun buildTopologyNodes(
    hosts: List<DiscoveredLanHost>,
    knownByKey: Map<String, KnownDevice> = emptyMap()
): List<TopologyNode> {
    if (hosts.isEmpty()) return emptyList()
    val gatewayIp = hosts.firstOrNull { it.ip.endsWith(".1") || it.ip.endsWith(".254") }?.ip
        ?: hosts.first().ip

    val grouped = LinkedHashMap<Int, MutableList<Pair<DiscoveredLanHost, Pair<String, DeviceCategory>>>>()
    var gatewayPair: Pair<DiscoveredLanHost, Pair<String, DeviceCategory>>? = null

    for (h in hosts) {
        val cls = DeviceClassifierEngine.classify(h)
        val info = cls.primaryType.label to cls.category
        if (h.ip == gatewayIp && gatewayPair == null) {
            gatewayPair = h to info
            continue
        }
        val ring = when (cls.category) {
            DeviceCategory.NETWORK_INFRA -> 1
            DeviceCategory.COMPUTE_SERVER, DeviceCategory.OFFICE_COMMS -> 2
            else -> 3
        }
        grouped.getOrPut(ring) { ArrayList() }.add(h to info)
    }

    val out = ArrayList<TopologyNode>(hosts.size)
    gatewayPair?.let { (gw, info) ->
        val known = lookupKnown(gw, knownByKey)
        out.add(
            TopologyNode(
                host = gw,
                label = known?.customLabel?.ifBlank { null } ?: gw.hostname.ifBlank { gw.ip },
                typeLabel = info.first,
                category = info.second,
                status = statusFor(known, isDefaultTrusted = true),
                isGateway = true,
                ringIndex = 0,
                angleRad = 0f,
                zOffset = 0f
            )
        )
    }

    for (ring in listOf(1, 2, 3)) {
        val members = grouped[ring] ?: continue
        val step = (2.0 * PI / members.size.coerceAtLeast(1)).toFloat()
        val ringPhase = ring * 0.42f
        members.forEachIndexed { idx, (h, info) ->
            val known = lookupKnown(h, knownByKey)
            val z = ((idx % 3) - 1) * (if (ring == 3) 0.24f else 0.14f)
            out.add(
                TopologyNode(
                    host = h,
                    label = known?.customLabel?.ifBlank { null } ?: h.hostname.ifBlank { h.ip.substringAfterLast('.') },
                    typeLabel = info.first,
                    category = info.second,
                    status = statusFor(known, isDefaultTrusted = false),
                    isGateway = false,
                    ringIndex = ring,
                    angleRad = ringPhase + idx * step,
                    zOffset = z
                )
            )
        }
    }
    return out
}

private fun lookupKnown(host: DiscoveredLanHost, map: Map<String, KnownDevice>): KnownDevice? {
    val macKey = host.mac?.trim()?.uppercase()
    if (!macKey.isNullOrEmpty() && map.containsKey(macKey)) return map[macKey]
    return map["IP:${host.ip.trim()}"]
}

private fun statusFor(known: KnownDevice?, isDefaultTrusted: Boolean): TopologyNodeStatus = when {
    known != null && !known.isOnline -> TopologyNodeStatus.OFFLINE
    known?.watched == true -> TopologyNodeStatus.WATCHED
    known?.trust == KnownDeviceTrust.TRUSTED -> TopologyNodeStatus.TRUSTED
    known?.trust == KnownDeviceTrust.UNKNOWN -> TopologyNodeStatus.UNKNOWN
    isDefaultTrusted -> TopologyNodeStatus.TRUSTED
    else -> TopologyNodeStatus.UNKNOWN
}

/**
 * Interactive zero-allocation Compose [Canvas] network topology supporting **2D Radial** and
 * **3D Orbit** views (drag rotate/pan, pinch zoom, tap node -> host detail).
 */
@Composable
fun Topology3DCanvas(
    hosts: List<DiscoveredLanHost>,
    knownDevices: List<KnownDevice> = emptyList(),
    onSelectHost: (DiscoveredLanHost) -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    var mode by remember { mutableStateOf(TopologyViewMode.ORBIT_3D) }
    var yaw by remember { mutableFloatStateOf(0.45f) }
    var pitch by remember { mutableFloatStateOf(0.62f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var selectedIp by remember { mutableStateOf<String?>(null) }

    val knownMap = remember(knownDevices) {
        knownDevices.associateBy { it.mac.trim().uppercase() }
    }
    val nodes = remember(hosts, knownMap) { buildTopologyNodes(hosts, knownMap) }
    val buffer = remember { TopologyProjectionBuffer(maxOf(nodes.size, 32)) }

    Column(modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TopologyViewMode.entries.forEach { m ->
                FilterChip(
                    selected = mode == m,
                    onClick = { mode = m },
                    label = { Text(m.label, style = MaterialTheme.typography.labelSmall) }
                )
            }
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = { yaw = 0.45f; pitch = 0.62f; panX = 0f; panY = 0f; zoom = 1f },
                modifier = Modifier.size(38.dp)
            ) { Icon(Icons.Rounded.Refresh, contentDescription = "Réinitialiser la vue", tint = cs.onSurfaceVariant) }
        }

        Surface(
            color = ext.canvasBg,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, ext.hudBorder),
            modifier = Modifier.weight(1f).fillMaxWidth()
        ) {
            if (nodes.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "Lancez un scan LAN pour afficher la topologie.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            } else {
                Canvas(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(mode) {
                            detectTransformGestures { _, pan, gestureZoom, _ ->
                                zoom = (zoom * gestureZoom).coerceIn(0.45f, 3.0f)
                                if (mode == TopologyViewMode.ORBIT_3D) {
                                    yaw += pan.x * 0.008f
                                    pitch = (pitch + pan.y * 0.008f).coerceIn(-1.25f, 1.35f)
                                } else {
                                    panX += pan.x
                                    panY += pan.y
                                }
                            }
                        }
                        .pointerInput(nodes, mode, yaw, pitch, panX, panY, zoom) {
                            detectTapGestures { tap ->
                                var bestIdx = -1
                                var bestDist = 42f
                                for (i in 0 until nodes.size) {
                                    val d = hypot(tap.x - buffer.screenX[i], tap.y - buffer.screenY[i])
                                    if (d < bestDist) {
                                        bestDist = d
                                        bestIdx = i
                                    }
                                }
                                if (bestIdx >= 0) {
                                    val hit = nodes[bestIdx].host
                                    selectedIp = hit.ip
                                    onSelectHost(hit)
                                }
                            }
                        }
                ) {
                    val count = nodes.size
                    buffer.ensureCapacity(count)
                    val cx = size.width * 0.5f + if (mode == TopologyViewMode.RADIAL_2D) panX else 0f
                    val cy = size.height * 0.5f + if (mode == TopologyViewMode.RADIAL_2D) panY else 0f
                    val baseR = minOf(size.width, size.height) * 0.42f * zoom

                    val cosY = cos(yaw)
                    val sinY = sin(yaw)
                    val cosP = cos(pitch)
                    val sinP = sin(pitch)

                    // Project nodes into pre-allocated scratch buffers (zero heap allocations).
                    for (i in 0 until count) {
                        val n = nodes[i]
                        val r = n.ringIndex / 3f
                        val x0 = if (n.isGateway) 0f else cos(n.angleRad) * r
                        val y0 = if (n.isGateway) 0f else sin(n.angleRad) * r
                        val z0 = if (mode == TopologyViewMode.ORBIT_3D) n.zOffset else 0f

                        if (mode == TopologyViewMode.RADIAL_2D) {
                            buffer.screenX[i] = cx + x0 * baseR
                            buffer.screenY[i] = cy + y0 * baseR
                            buffer.depth[i] = n.ringIndex.toFloat()
                            buffer.scale[i] = 1f
                        } else {
                            val rx = x0 * cosY - z0 * sinY
                            val rz1 = x0 * sinY + z0 * cosY
                            val ry = y0 * cosP - rz1 * sinP
                            val rz2 = y0 * sinP + rz1 * cosP
                            val persp = 2.6f / (2.6f + rz2)
                            buffer.screenX[i] = cx + rx * baseR * persp
                            buffer.screenY[i] = cy + ry * baseR * persp
                            buffer.depth[i] = rz2
                            buffer.scale[i] = persp
                        }
                    }

                    // Reference rings
                    for (ring in 1..3) {
                        val rr = baseR * (ring / 3f)
                        drawCircle(
                            color = ext.canvasGridMajor.copy(alpha = 0.55f),
                            radius = rr,
                            center = Offset(cx, cy),
                            style = Stroke(width = 1.1f)
                        )
                    }

                    // Links from gateway core (index 0 when present)
                    val gwX = buffer.screenX[0]
                    val gwY = buffer.screenY[0]
                    for (i in 1 until count) {
                        val n = nodes[i]
                        val edgeColor = statusColor(n.status, ext.statusOk, ext.accentCyan, ext.statusWarn, ext.statusError)
                        drawLine(
                            color = edgeColor.copy(alpha = 0.30f),
                            start = Offset(gwX, gwY),
                            end = Offset(buffer.screenX[i], buffer.screenY[i]),
                            strokeWidth = 1.4f * buffer.scale[i]
                        )
                    }

                    // Depth-sorted nodes
                    buffer.sortBackToFront(count)
                    for (orderIdx in 0 until count) {
                        val i = buffer.drawOrder[orderIdx]
                        val n = nodes[i]
                        val sx = buffer.screenX[i]
                        val sy = buffer.screenY[i]
                        val sc = buffer.scale[i]
                        val nodeColor = statusColor(n.status, ext.statusOk, ext.accentCyan, ext.statusWarn, ext.statusError)
                        val rad = (if (n.isGateway) 16f else 10f) * sc.coerceIn(0.65f, 1.45f)

                        if (n.host.ip == selectedIp || n.isGateway) {
                            drawCircle(
                                color = nodeColor.copy(alpha = 0.25f),
                                radius = rad + 6f,
                                center = Offset(sx, sy)
                            )
                        }
                        drawCircle(color = nodeColor, radius = rad, center = Offset(sx, sy))
                        drawCircle(
                            color = Color.White.copy(alpha = if (n.host.ip == selectedIp) 0.95f else 0.5f),
                            radius = rad,
                            center = Offset(sx, sy),
                            style = Stroke(width = if (n.host.ip == selectedIp) 2.4f else 1.1f)
                        )
                    }
                }
            }
        }

        // Compact legend + selected node summary
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            LegendDot(ext.statusOk, "Connu")
            LegendDot(ext.accentCyan, "Surveillé")
            LegendDot(ext.statusWarn, "Inconnu")
            LegendDot(ext.statusError, "Hors ligne")
            Spacer(Modifier.weight(1f))
            Text("${nodes.size} nœuds", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
        }

        nodes.firstOrNull { it.host.ip == selectedIp }?.let { sel ->
            Text(
                "${sel.label} · ${sel.host.ip} · ${sel.typeLabel}",
                style = MonoNumericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                color = ext.accentCyan,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun statusColor(
    status: TopologyNodeStatus,
    ok: Color,
    watched: Color,
    warn: Color,
    err: Color
): Color = when (status) {
    TopologyNodeStatus.TRUSTED -> ok
    TopologyNodeStatus.WATCHED -> watched
    TopologyNodeStatus.UNKNOWN -> warn
    TopologyNodeStatus.OFFLINE -> err
}
