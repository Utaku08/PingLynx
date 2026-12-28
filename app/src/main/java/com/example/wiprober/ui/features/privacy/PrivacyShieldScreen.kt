package com.example.wiprober.ui.features.privacy

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.bleSightingHistoryDao
import com.example.wiprober.engine.privacy.*
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlinx.coroutines.launch
import java.util.Locale

private enum class PrivacyTab(val label: String) {
    CAMERAS("Caméras"),
    TRACKERS("Trackers BLE"),
    RADAR("Radar"),
    EMF("EMF µT"),
    IR_CAMERA("IR / Optique")
}

private val PHYSICAL_CHECKLIST = listOf(
    "Détecteurs de fumée / plafonniers",
    "Miroirs (test du doigt : reflet sans écart)",
    "Chargeurs USB muraux / multiprises",
    "Réveils numériques / horloges murales",
    "Grilles d'aération et bouches HVAC",
    "Décodeurs TV / routeurs / enceintes"
)

/**
 * Cohesive 5-tab Privacy Shield suite in [PingLynxTheme]:
 * 1) Caméras Wi-Fi/P2P, 2) Trackers BLE + multi-location badge, 3) Radar Proximité chaud/froid,
 * 4) Détecteur EMF µT + sparkline + zéro, 5) Caméra IR + checklist physique d'inspection.
 */
@Composable
fun PrivacyShieldScreen(
    activeCidr: String,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var activeTab by remember { mutableStateOf(PrivacyTab.CAMERAS) }
    var selectedTrackerKey by remember { mutableStateOf<String?>(null) }
    val ctx = LocalContext.current
    val bleEngine = remember { BleTrackerDetectorEngine(ctx) }
    val trackers by bleEngine.observeTrackers().collectAsState(initial = emptyList())
    val selectedTracker = remember(trackers, selectedTrackerKey) {
        trackers.firstOrNull { it.trackerKey == selectedTrackerKey } ?: trackers.firstOrNull()
    }

    Column(modifier.fillMaxSize()) {
        if (onBack != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onBack) { Icon(Icons.Rounded.ArrowBack, contentDescription = "Retour") }
                Icon(Icons.Rounded.PrivacyTip, null, tint = PingLynxThemeTokens.colors.accentCyan)
                Spacer(Modifier.width(8.dp))
                Text("Privacy Shield", style = MaterialTheme.typography.titleMedium)
            }
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            PrivacyTab.entries.forEach { t ->
                FilterChip(
                    selected = activeTab == t,
                    onClick = { activeTab = t },
                    label = { Text(t.label, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }

        when (activeTab) {
            PrivacyTab.CAMERAS -> CamerasSweepTab(activeCidr)
            PrivacyTab.TRACKERS -> BleTrackersTab(trackers) { tracker ->
                selectedTrackerKey = tracker.trackerKey
                activeTab = PrivacyTab.RADAR
            }
            PrivacyTab.RADAR -> ProximityRadarCanvas(selectedTracker, Modifier.weight(1f))
            PrivacyTab.EMF -> EmfDetectorTab()
            PrivacyTab.IR_CAMERA -> IrInspectionTab()
        }
    }
}

@Composable
private fun CamerasSweepTab(activeCidr: String) {
    val scope = rememberCoroutineScope()
    val sweeper = remember { LocalCameraSweepEngine() }
    var cidr by remember(activeCidr) { mutableStateOf(activeCidr.ifBlank { "192.168.1.0/24" }) }
    var scanning by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf<List<DetectedCameraCandidate>>(emptyList()) }
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme

    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(cidr, { cidr = it }, label = { Text("Sous-réseau local (RFC1918)") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(
                enabled = !scanning,
                onClick = {
                    scanning = true
                    scope.launch {
                        candidates = sweeper.sweepLocalSubnet(cidr)
                        scanning = false
                    }
                },
                modifier = Modifier.height(52.dp)
            ) { Text(if (scanning) "…" else "Sweep") }
        }
        if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!scanning && candidates.isEmpty()) {
                item {
                    Text(
                        "Sweep local lecture seule : ONVIF WS-Discovery, RTSP (554/8554) et ports P2P/SDK.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }
            items(candidates, key = { it.ip }) { cam ->
                Surface(
                    color = cs.surfaceContainer,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.8.dp, ext.statusWarn.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            Text(cam.ip, style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold))
                            Text("${cam.confidencePercent}%", style = MonoNumericStyle.copy(fontSize = 12.sp), color = ext.statusWarn)
                        }
                        Text(
                            cam.protocols.joinToString(" · ") { it.name },
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.accentCyan
                        )
                        if (cam.evidenceTags.isNotEmpty() || cam.serverBanner.isNotBlank()) {
                            Text(
                                (cam.evidenceTags + listOfNotNull(cam.serverBanner.ifBlank { null })).joinToString(" · "),
                                style = MonoNumericStyle.copy(fontSize = 10.sp),
                                color = cs.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BleTrackersTab(
    trackers: List<DetectedBleTracker>,
    onOpenRadar: (DetectedBleTracker) -> Unit
) {
    val ctx = LocalContext.current
    val bleDao = remember { AppDatabase.getInstance(ctx).bleSightingHistoryDao() }
    val sightings by bleDao.observeRecent(sinceMs = System.currentTimeMillis() - 86_400_000L).collectAsState(initial = emptyList())
    val assessments = remember(sightings, trackers) {
        val byKey = sightings.groupBy { it.trackerKey }
        trackers.associate { t ->
            t.trackerKey to BleStalkingDetector.assessPersistence(t.trackerKey, t.brand.name, byKey[t.trackerKey].orEmpty())
        }
    }
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme

    LazyColumn(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (trackers.isEmpty()) {
            item {
                Text(
                    "Aucun tracker BLE détecté (AirTag, SmartTag, Tile, Google Find My, DULT).",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }
        items(trackers, key = { it.trackerKey }) { t ->
            val assess = assessments[t.trackerKey]
            val riskColor = when (assess?.riskLevel) {
                StalkingRiskLevel.HIGH -> ext.statusError
                StalkingRiskLevel.ELEVATED -> ext.statusWarn
                StalkingRiskLevel.LOW -> ext.accentCyan
                else -> ext.statusOk
            }
            Surface(
                color = cs.surfaceContainer,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(0.8.dp, ext.hudBorder),
                onClick = { onOpenRadar(t) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(t.brand.displayName, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${t.proximityScore}% · ${t.rssiDbm} dBm",
                            style = MonoNumericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                            color = proximityZoneColor(t.proximityZone)
                        )
                    }
                    Text("${t.macAddress} · ${t.payloadHint}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (t.isSeparatedFromOwner) {
                            BadgePill("Séparé", ext.statusWarn)
                        }
                        if (assess != null && assess.distinctLocations >= 2) {
                            BadgePill("${assess.distinctLocations} lieux · ${assess.riskLevel.name}", riskColor)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmfDetectorTab() {
    val ctx = LocalContext.current
    val controller = remember { EmfSensorController(ctx) }
    val detector = remember { EmfFieldDetector() }
    val reading by controller.observe(detector).collectAsState(initial = null)
    val history = remember { FloatArray(64) }
    var head by remember { mutableIntStateOf(0) }
    var count by remember { mutableIntStateOf(0) }
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme

    LaunchedEffect(reading?.timestampMs) {
        reading?.let { r ->
            history[head] = r.magnitudeUt
            head = (head + 1) % history.size
            if (count < history.size) count++
        }
    }

    val alertColor = when (reading?.alertLevel) {
        EmfAlertLevel.STRONG_ANOMALY -> ext.statusError
        EmfAlertLevel.SPIKE_WARNING -> ext.statusWarn
        EmfAlertLevel.ELEVATED -> ext.accentCyan
        else -> ext.statusOk
    }

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!controller.isAvailable()) {
            Text("Magnétomètre indisponible sur cet appareil.", color = cs.error, style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        Surface(
            color = cs.surfaceContainer,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, alertColor.copy(alpha = 0.7f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Champ magnétique", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                Text(
                    String.format(Locale.US, "%.1f µT", reading?.magnitudeUt ?: 0f),
                    style = MonoNumericStyle.copy(fontSize = 32.sp, fontWeight = FontWeight.Bold),
                    color = alertColor
                )
                Text(
                    String.format(Locale.US, "Δ %.1f µT · Pic %.1f µT · %s", reading?.deltaUt ?: 0f, reading?.peakDeltaUt ?: 0f, reading?.alertLevel?.name ?: "NORMAL"),
                    style = MonoNumericStyle.copy(fontSize = 11.sp),
                    color = cs.onSurfaceVariant
                )
            }
        }

        // Zero-alloc sparkline
        Surface(
            color = ext.canvasBg,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(0.8.dp, ext.hudBorder),
            modifier = Modifier.fillMaxWidth().height(120.dp)
        ) {
            val tick = count + head // trigger redraw
            Canvas(Modifier.fillMaxSize().padding(8.dp)) {
                if (tick <= 1 || count < 2) return@Canvas
                val maxVal = 140f
                val path = Path()
                for (i in 0 until count) {
                    val idx = (head - count + i + history.size) % history.size
                    val x = (i.toFloat() / (history.size - 1).coerceAtLeast(1)) * size.width
                    val y = size.height - (history[idx].coerceIn(0f, maxVal) / maxVal) * size.height
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color = alertColor, style = Stroke(width = 3f))
                val baseLine = reading?.baselineUt ?: 45f
                val by = size.height - (baseLine.coerceIn(0f, maxVal) / maxVal) * size.height
                drawLine(ext.canvasGridMajor, Offset(0f, by), Offset(size.width, by), strokeWidth = 1.2f)
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { detector.zeroBaseline() }, Modifier.weight(1f).height(46.dp)) { Text("Zéro") }
            OutlinedButton(onClick = { detector.resetPeak() }, Modifier.weight(1f).height(46.dp)) { Text("Reset Pic") }
        }
    }
}

@Composable
private fun IrInspectionTab() {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val controller = remember { IrCameraController(ctx) }
    var active by remember { mutableStateOf(false) }
    var analysis by remember { mutableStateOf<IrFrameAnalysis?>(null) }
    var irStatusError by remember { mutableStateOf<String?>(null) }
    var checkedItems by remember { mutableStateOf(emptySet<Int>()) }
    val bitmap = remember { Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888) }
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme

    DisposableEffect(active, owner) {
        if (active) {
            val started = controller.start(owner) { res ->
                bitmap.setPixels(res.falseColorArgb, 0, res.gridWidth, 0, 0, res.gridWidth, res.gridHeight)
                analysis = res
            }
            if (!started) {
                active = false
                irStatusError = "Caméra indisponible ou permission refusée"
            } else {
                irStatusError = null
            }
        }
        onDispose { controller.stop() }
    }

    LazyColumn(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            val currentAnalysis = analysis
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    if (currentAnalysis != null) "Hotspots IR: ${currentAnalysis.hotspots.size} (max ${currentAnalysis.maxLuma})" else "Caméra IR fausse couleur",
                    style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                )
                Button(onClick = { active = !active }) { Text(if (active) "Arrêter" else "Démarrer") }
            }
        }
        irStatusError?.let { err ->
            item {
                Text(err, style = MaterialTheme.typography.bodySmall, color = cs.error)
            }
        }
        item {
            Box(
                Modifier.fillMaxWidth().height(190.dp).background(ext.canvasBg, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center
            ) {
                if (active && analysis != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Aperçu IR fausse couleur",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        "Éteignez la lumière et activez l'analyse IR pour repérer les LEDs invisibles.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
        item {
            Text("Checklist physique d'inspection", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
        }
        items(PHYSICAL_CHECKLIST.indices.toList()) { idx ->
            val checked = idx in checkedItems
            Surface(
                color = cs.surfaceContainer,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(0.6.dp, ext.hudBorder),
                onClick = { checkedItems = if (checked) checkedItems - idx else checkedItems + idx },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = checked, onCheckedChange = { checkedItems = if (it) checkedItems + idx else checkedItems - idx })
                    Text(PHYSICAL_CHECKLIST[idx], style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun BadgePill(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.16f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(0.6.dp, color.copy(alpha = 0.65f))
    ) {
        Text(
            text,
            style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}
