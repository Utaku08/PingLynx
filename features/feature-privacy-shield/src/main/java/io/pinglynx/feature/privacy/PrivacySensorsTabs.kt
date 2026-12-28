package io.pinglynx.feature.privacy

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale

private val PHYSICAL_CHECKLIST = listOf(
    "Détecteurs de fumée / plafonniers",
    "Miroirs (test du doigt : reflet sans écart)",
    "Chargeurs USB muraux / multiprises",
    "Réveils numériques / horloges murales",
    "Grilles d'aération et bouches HVAC",
    "Décodeurs TV / routeurs / enceintes"
)

/**
 * Pure Compose EMF magnetometer detector tab with gauge, sparkline from [historyUt],
 * and zero/peak controls.
 */
@Composable
internal fun EmfDetectorTab(
    reading: PrivacyEmfReading?,
    historyUt: List<Float>,
    isActive: Boolean,
    degraded: EngineState.Degraded?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onZeroBaseline: () -> Unit,
    onResetPeak: () -> Unit,
    onRemediation: ((RemediationAction) -> Unit)?
) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val sparklinePath = remember { Path() }

    val alertColor = when (reading?.alertLevel) {
        PrivacyEmfAlertLevel.STRONG_ANOMALY -> ext.statusError
        PrivacyEmfAlertLevel.SPIKE_WARNING -> ext.statusWarn
        PrivacyEmfAlertLevel.ELEVATED -> ext.accentCyan
        PrivacyEmfAlertLevel.NORMAL, null -> ext.statusOk
    }

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                if (isActive) "Magnétomètre actif" else "Magnétomètre en pause",
                style = MaterialTheme.typography.titleSmall
            )
            Button(onClick = if (isActive) onStop else onStart) {
                Text(if (isActive) "Arrêter" else "Démarrer")
            }
        }

        if (degraded != null) PrivacyDegradedCard(degraded, onStart, onRemediation)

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
                    String.format(
                        Locale.US,
                        "Δ %.1f µT · Pic %.1f µT · %s",
                        reading?.deltaUt ?: 0f,
                        reading?.peakDeltaUt ?: 0f,
                        reading?.alertLevel?.name ?: "NORMAL"
                    ),
                    style = MonoNumericStyle.copy(fontSize = 11.sp),
                    color = cs.onSurfaceVariant
                )
                if (reading != null) {
                    Text(
                        String.format(Locale.US, "X %.1f · Y %.1f · Z %.1f µT", reading.bxUt, reading.byUt, reading.bzUt),
                        style = MonoNumericStyle.copy(fontSize = 10.sp),
                        color = cs.onSurfaceVariant
                    )
                }
            }
        }

        Surface(
            color = ext.canvasBg,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(0.8.dp, ext.hudBorder),
            modifier = Modifier.fillMaxWidth().height(120.dp)
        ) {
            Canvas(Modifier.fillMaxSize().padding(8.dp)) {
                if (historyUt.size < 2) return@Canvas
                val maxVal = maxOf(140f, historyUt.maxOrNull() ?: 140f)
                val stepDenominator = (historyUt.size - 1).coerceAtLeast(1)
                sparklinePath.reset()
                historyUt.forEachIndexed { index, value ->
                    val x = (index.toFloat() / stepDenominator) * size.width
                    val y = size.height - (value.coerceIn(0f, maxVal) / maxVal) * size.height
                    if (index == 0) sparklinePath.moveTo(x, y) else sparklinePath.lineTo(x, y)
                }
                drawPath(sparklinePath, color = alertColor, style = Stroke(width = 3f))
                val baseLine = reading?.baselineUt ?: 45f
                val by = size.height - (baseLine.coerceIn(0f, maxVal) / maxVal) * size.height
                drawLine(
                    color = ext.canvasGridMajor,
                    start = Offset(0f, by),
                    end = Offset(size.width, by),
                    strokeWidth = 1.2f
                )
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onZeroBaseline, modifier = Modifier.weight(1f).height(46.dp)) { Text("Zéro") }
            OutlinedButton(onClick = onResetPeak, modifier = Modifier.weight(1f).height(46.dp)) { Text("Reset Pic") }
        }
    }
}

/**
 * Pure Compose IR/optical inspection tab rendering [PrivacyIrFrame.argbPixels]
 * without any direct hardware or camera dependencies.
 */
@Composable
internal fun IrInspectionTab(
    frame: PrivacyIrFrame?,
    isActive: Boolean,
    degraded: EngineState.Degraded?,
    checkedIndices: Set<Int>,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onToggleChecklistItem: (Int) -> Unit,
    onRemediation: ((RemediationAction) -> Unit)?
) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val renderedBitmap: ImageBitmap? = remember(frame) { frame?.toImageBitmapOrNull() }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (frame != null) {
                        "Hotspots IR: ${frame.hotspotCount} (max ${frame.peakLuma})"
                    } else {
                        "Caméra IR fausse couleur"
                    },
                    style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                )
                Button(onClick = if (isActive) onStop else onStart) {
                    Text(if (isActive) "Arrêter" else "Démarrer")
                }
            }
        }

        if (degraded != null) {
            item {
                PrivacyDegradedCard(
                    degraded = degraded,
                    onRetry = onStart,
                    onRemediation = onRemediation
                )
            }
        }

        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(190.dp)
                    .background(ext.canvasBg, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center
            ) {
                if (renderedBitmap != null && frame != null) {
                    Image(
                        bitmap = renderedBitmap,
                        contentDescription = "Aperçu IR fausse couleur",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                    if (frame.hotspots.isNotEmpty()) {
                        Canvas(Modifier.fillMaxSize()) {
                            frame.hotspots.forEach { hotspot ->
                                val cx = hotspot.xRatio.coerceIn(0f, 1f) * size.width
                                val cy = hotspot.yRatio.coerceIn(0f, 1f) * size.height
                                val radius = (hotspot.radiusRatio.coerceIn(0.02f, 0.25f) * minOf(size.width, size.height))
                                val color = when (hotspot.severity) {
                                    PrivacyIrHotspotSeverity.HIGH -> ext.statusError
                                    PrivacyIrHotspotSeverity.MEDIUM -> ext.statusWarn
                                    PrivacyIrHotspotSeverity.LOW -> ext.accentCyan
                                }
                                drawCircle(
                                    color = color,
                                    radius = radius,
                                    center = Offset(cx, cy),
                                    style = Stroke(width = 2.2f)
                                )
                            }
                        }
                    }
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
            Text(
                "Checklist physique d'inspection",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        items(PHYSICAL_CHECKLIST.indices.toList()) { idx ->
            val checked = idx in checkedIndices
            Surface(
                color = cs.surfaceContainer,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(0.6.dp, ext.hudBorder),
                onClick = { onToggleChecklistItem(idx) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = checked, onCheckedChange = { onToggleChecklistItem(idx) })
                    Text(PHYSICAL_CHECKLIST[idx], style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private fun PrivacyIrFrame.toImageBitmapOrNull(): ImageBitmap? {
    if (width <= 0 || height <= 0) return null
    val requiredPixels = width.toLong() * height.toLong()
    if (requiredPixels <= 0L || requiredPixels > argbPixels.size.toLong()) return null
    return runCatching {
        Bitmap.createBitmap(argbPixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }.getOrNull()
}
