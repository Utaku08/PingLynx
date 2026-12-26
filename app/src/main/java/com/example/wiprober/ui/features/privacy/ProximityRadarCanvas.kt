package com.example.wiprober.ui.features.privacy

import android.media.AudioManager
import android.media.ToneGenerator
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.privacy.DetectedBleTracker
import com.example.wiprober.engine.privacy.ProximityTrend
import com.example.wiprober.engine.privacy.ProximityZone
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Hot/cold color mapping for a BLE tracker proximity zone. */
fun proximityZoneColor(zone: ProximityZone): Color = when (zone) {
    ProximityZone.BURNING_HOT -> Color(0xFFFF1744)
    ProximityZone.HOT -> Color(0xFFFF6D00)
    ProximityZone.WARM -> Color(0xFFFFB300)
    ProximityZone.COOL -> Color(0xFF00E5FF)
    ProximityZone.COLD -> Color(0xFF607D8B)
}

/**
 * Real-time zero-allocation hot/cold BLE proximity radar with optional haptic pulses and
 * synthesized audio beep whose cadence scales with proximity score (`0..100%`).
 */
@Composable
fun ProximityRadarCanvas(
    tracker: DetectedBleTracker?,
    modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    var hapticsEnabled by remember { mutableStateOf(true) }
    var audioEnabled by remember { mutableStateOf(false) }

    val toneGen = remember {
        runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 60) }.getOrNull()
    }
    DisposableEffect(Unit) {
        onDispose { runCatching { toneGen?.release() } }
    }

    val score = tracker?.proximityScore ?: 0
    val zone = tracker?.proximityZone ?: ProximityZone.COLD
    val zoneColor = proximityZoneColor(zone)

    val transition = rememberInfiniteTransition(label = "proximity_radar")
    val sweepAngleDeg by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = (2600 - score * 16).coerceIn(700, 2600), easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "sweep"
    )
    val pulse by transition.animateFloat(
        initialValue = 0.85f,
        targetValue = 1.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = (1100 - score * 7).coerceIn(300, 1100)),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )

    // Throttled haptic + optional beep feedback driven by proximity score.
    LaunchedEffect(tracker?.trackerKey, score, hapticsEnabled, audioEnabled) {
        if (tracker == null || score < 25) return@LaunchedEffect
        val intervalMs = (1400L - score * 11L).coerceIn(220L, 1400L)
        while (true) {
            if (hapticsEnabled) {
                runCatching { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
            }
            if (audioEnabled) {
                runCatching { toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 55) }
            }
            delay(intervalMs)
        }
    }

    Column(
        modifier.fillMaxSize().padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    tracker?.brand?.displayName ?: "Aucun tracker sélectionné",
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    tracker?.let { "${it.macAddress} · ${it.payloadHint}" }
                        ?: "Sélectionnez un tracker dans l'onglet Trackers BLE",
                    style = MonoNumericStyle.copy(fontSize = 10.sp),
                    color = cs.onSurfaceVariant
                )
            }
            IconToggleButton(checked = hapticsEnabled, onCheckedChange = { hapticsEnabled = it }) {
                Icon(
                    Icons.Rounded.Vibration,
                    contentDescription = "Haptique",
                    tint = if (hapticsEnabled) ext.accentCyan else cs.onSurfaceVariant
                )
            }
            IconToggleButton(checked = audioEnabled, onCheckedChange = { audioEnabled = it }) {
                Icon(
                    if (audioEnabled) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeOff,
                    contentDescription = "Bip audio",
                    tint = if (audioEnabled) ext.accentEmerald else cs.onSurfaceVariant
                )
            }
        }

        Box(Modifier.weight(1f).aspectRatio(1f, matchHeightConstraintsFirst = true), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize().padding(8.dp)) {
                val center = Offset(size.width * 0.5f, size.height * 0.5f)
                val maxR = minOf(size.width, size.height) * 0.48f

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(zoneColor.copy(alpha = 0.22f), ext.canvasBg),
                        center = center,
                        radius = maxR
                    ),
                    radius = maxR,
                    center = center
                )

                for (i in 1..4) {
                    drawCircle(
                        color = ext.canvasGridMajor.copy(alpha = 0.55f),
                        radius = maxR * (i / 4f),
                        center = center,
                        style = Stroke(width = 1.2f)
                    )
                }
                drawLine(ext.canvasGrid.copy(alpha = 0.6f), Offset(center.x - maxR, center.y), Offset(center.x + maxR, center.y), 1f)
                drawLine(ext.canvasGrid.copy(alpha = 0.6f), Offset(center.x, center.y - maxR), Offset(center.x, center.y + maxR), 1f)

                val sweepRad = (sweepAngleDeg * PI / 180.0).toFloat()
                drawLine(
                    color = zoneColor.copy(alpha = 0.7f),
                    start = center,
                    end = Offset(center.x + cos(sweepRad) * maxR, center.y + sin(sweepRad) * maxR),
                    strokeWidth = 2.6f
                )

                if (tracker != null) {
                    val normDist = (1f - score / 100f).coerceIn(0.06f, 0.94f)
                    val targetR = maxR * normDist
                    val blipAngle = (tracker.trackerKey.hashCode() and 0xFF) / 255f * (2f * PI.toFloat())
                    val blipPos = Offset(center.x + cos(blipAngle) * targetR, center.y + sin(blipAngle) * targetR)

                    drawCircle(color = zoneColor.copy(alpha = 0.28f), radius = 22f * pulse, center = blipPos)
                    drawCircle(color = zoneColor, radius = 10f, center = blipPos)
                    drawCircle(color = Color.White, radius = 10f, center = blipPos, style = Stroke(width = 2f))
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "$score%",
                    style = MonoNumericStyle.copy(fontSize = 32.sp, fontWeight = FontWeight.Bold),
                    color = zoneColor
                )
                Text(
                    zone.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface
                )
            }
        }

        if (tracker != null) {
            val trendLabel = when (tracker.trend) {
                ProximityTrend.APPROACHING -> "Approche ↑"
                ProximityTrend.RECEDING -> "Éloignement ↓"
                ProximityTrend.STEADY -> "Stable →"
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                RadarMetric("RSSI", "${tracker.rssiDbm} dBm")
                RadarMetric("Distance", String.format(Locale.US, "~%.1f m", tracker.estimatedDistanceMeters))
                RadarMetric("Tendance", trendLabel)
            }
        }
    }
}

@Composable
private fun RadarMetric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold))
    }
}
