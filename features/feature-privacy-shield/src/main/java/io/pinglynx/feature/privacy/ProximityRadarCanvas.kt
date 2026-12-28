package io.pinglynx.feature.privacy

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
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Hot/cold color mapping for a BLE tracker proximity zone. */
fun privacyZoneColor(zone: PrivacyProximityZone): Color = when (zone) {
    PrivacyProximityZone.BURNING_HOT -> Color(0xFFFF1744)
    PrivacyProximityZone.HOT -> Color(0xFFFF6D00)
    PrivacyProximityZone.WARM -> Color(0xFFFFB300)
    PrivacyProximityZone.COOL -> Color(0xFF00E5FF)
    PrivacyProximityZone.COLD -> Color(0xFF607D8B)
}

/**
 * Pure Compose hot/cold BLE proximity radar backed by [PrivacyBleTracker],
 * [PrivacyProximityZone], and [PrivacyProximityTrend].
 */
@Composable
fun ProximityRadarCanvas(
    tracker: PrivacyBleTracker?,
    degraded: EngineState.Degraded? = null,
    onRetry: () -> Unit = {},
    onRemediation: ((RemediationAction) -> Unit)? = null,
    onAudioPulse: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    var hapticsEnabled by remember { mutableStateOf(true) }
    var audioEnabled by remember { mutableStateOf(false) }

    val score = tracker?.proximityScore ?: 0
    val zone = tracker?.proximityZone ?: PrivacyProximityZone.COLD
    val zoneColor = privacyZoneColor(zone)
    val gridMajorColor = remember(ext.canvasGridMajor) { ext.canvasGridMajor.copy(alpha = 0.55f) }
    val gridMinorColor = remember(ext.canvasGrid) { ext.canvasGrid.copy(alpha = 0.6f) }
    val sweepColor = remember(zoneColor) { zoneColor.copy(alpha = 0.7f) }
    val haloColor = remember(zoneColor) { zoneColor.copy(alpha = 0.28f) }
    val glowStartColor = remember(zoneColor) { zoneColor.copy(alpha = 0.22f) }
    val gridStroke = remember { Stroke(width = 1.2f) }
    val blipOutlineStroke = remember { Stroke(width = 2f) }
    val blipAngleRad = remember(tracker?.trackerKey) {
        val keyHash = tracker?.trackerKey?.hashCode() ?: 0
        ((keyHash and 0xFF) / 255f) * (2f * PI.toFloat())
    }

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

    LaunchedEffect(tracker?.trackerKey, score, hapticsEnabled, audioEnabled) {
        if (tracker == null || score < 25) return@LaunchedEffect
        val intervalMs = (1400L - score * 11L).coerceIn(220L, 1400L)
        while (true) {
            if (hapticsEnabled) {
                runCatching { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
            }
            if (audioEnabled) {
                onAudioPulse?.invoke()
            }
            delay(intervalMs)
        }
    }

    Column(
        modifier.fillMaxSize().padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (degraded != null) {
            PrivacyDegradedCard(
                degraded = degraded,
                onRetry = onRetry,
                onRemediation = onRemediation
            )
        }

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

        Box(
            Modifier.weight(1f).aspectRatio(1f, matchHeightConstraintsFirst = true),
            contentAlignment = Alignment.Center
        ) {
            Canvas(Modifier.fillMaxSize().padding(8.dp)) {
                val center = Offset(size.width * 0.5f, size.height * 0.5f)
                val maxR = minOf(size.width, size.height) * 0.48f

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glowStartColor, ext.canvasBg),
                        center = center,
                        radius = maxR
                    ),
                    radius = maxR,
                    center = center
                )

                for (i in 1..4) {
                    drawCircle(
                        color = gridMajorColor,
                        radius = maxR * (i / 4f),
                        center = center,
                        style = gridStroke
                    )
                }
                drawLine(gridMinorColor, Offset(center.x - maxR, center.y), Offset(center.x + maxR, center.y), 1f)
                drawLine(gridMinorColor, Offset(center.x, center.y - maxR), Offset(center.x, center.y + maxR), 1f)

                val sweepRad = (sweepAngleDeg * PI / 180.0).toFloat()
                drawLine(
                    color = sweepColor,
                    start = center,
                    end = Offset(center.x + cos(sweepRad) * maxR, center.y + sin(sweepRad) * maxR),
                    strokeWidth = 2.6f
                )

                if (tracker != null) {
                    val normDist = (1f - score / 100f).coerceIn(0.06f, 0.94f)
                    val targetR = maxR * normDist
                    val blipPos = Offset(
                        center.x + cos(blipAngleRad) * targetR,
                        center.y + sin(blipAngleRad) * targetR
                    )

                    drawCircle(color = haloColor, radius = 22f * pulse, center = blipPos)
                    drawCircle(color = zoneColor, radius = 10f, center = blipPos)
                    drawCircle(color = Color.White, radius = 10f, center = blipPos, style = blipOutlineStroke)
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "$score%",
                    style = MonoNumericStyle.copy(fontSize = 32.sp, fontWeight = FontWeight.Bold),
                    color = zoneColor
                )
                Text(zone.label, style = MaterialTheme.typography.labelMedium, color = cs.onSurface)
            }
        }

        if (tracker != null) {
            val trendLabel = when (tracker.trend) {
                PrivacyProximityTrend.APPROACHING -> "Approche ↑"
                PrivacyProximityTrend.RECEDING -> "Éloignement ↓"
                PrivacyProximityTrend.STEADY -> "Stable →"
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
