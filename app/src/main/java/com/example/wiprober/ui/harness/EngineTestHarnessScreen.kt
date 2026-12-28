package com.example.wiprober.ui.harness

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.ui.SafeFeatureHost
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.bus.SystemHealth
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlinx.coroutines.flow.Flow

/**
 * Dedicated on-device Banc d'Essai Moteurs (`M0..M7`) wrapped inside [SafeFeatureHost].
 * Allows validating every engine in both Debug and Release (R8) builds prior to F1..F10 migration.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EngineTestHarnessScreen(
    state: EngineHarnessUiState,
    errorFlow: Flow<Throwable>,
    onBack: () -> Unit,
    onTestEngine: (EngineId) -> Unit,
    onToggleStress: () -> Unit,
    onToggleCamera: (Boolean) -> Unit,
    onCopyReport: () -> Unit,
    onRemediation: (RemediationAction) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    SafeFeatureHost(
        featureId = "engine-test-harness",
        engineState = EngineState.Running,
        errorFlow = errorFlow,
        onRetry = onRetry,
        onRemediation = onRemediation,
        modifier = modifier
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Banc d'Essai Moteurs", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "M0..M7 · ${if (state.isDebugBuild) "DEBUG" else "RELEASE R8"}",
                                style = MonoNumericStyle.copy(fontSize = 11.sp),
                                color = if (state.isDebugBuild) ext.accentCyan else ext.statusOk
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
                        }
                    },
                    actions = {
                        IconButton(onClick = onCopyReport, modifier = Modifier.size(44.dp)) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = "Copier Rapport Diagnostic")
                        }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(cs.background)
                    .padding(innerPadding)
            ) {
                HarnessControlHeader(
                    state = state,
                    onToggleStress = onToggleStress,
                    onCopyReport = onCopyReport
                )
                HorizontalDivider(color = ext.hudBorder, thickness = 0.6.dp)
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(state.cards, key = { it.engineId.key }) { card ->
                        EngineHarnessCard(
                            card = card,
                            cameraAttached = state.cameraAttached,
                            onTest = { onTestEngine(card.engineId) },
                            onToggleCamera = onToggleCamera,
                            onRemediation = onRemediation
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HarnessControlHeader(
    state: EngineHarnessUiState,
    onToggleStress: () -> Unit,
    onCopyReport: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val healthColor = when (state.systemHealth) {
        SystemHealth.HEALTHY -> ext.statusOk
        SystemHealth.DEGRADED -> ext.statusWarn
        SystemHealth.STOPPED -> cs.onSurfaceVariant
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            StatusPill(text = state.systemHealth.name, color = healthColor)
            Text(
                "${state.runningCount}/8 actifs · ${state.degradedCount} dégradé(s)",
                style = MonoNumericStyle.copy(fontSize = 12.sp),
                color = cs.onSurfaceVariant
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onToggleStress,
                colors = if (state.isStressRunning) {
                    ButtonDefaults.buttonColors(containerColor = ext.statusError, contentColor = cs.onError)
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier.weight(1f).height(44.dp)
            ) {
                Icon(
                    if (state.isStressRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (state.isStressRunning) "Arrêter (${state.stressRemainingSec}s)" else "Tout Tester (Stress 30s)",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium
                )
            }
            OutlinedButton(
                onClick = onCopyReport,
                modifier = Modifier.height(44.dp)
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Rapport", style = MaterialTheme.typography.labelMedium)
            }
        }
        if (state.isStressRunning) {
            val progress = ((EngineTestHarnessViewModel.STRESS_DURATION_SEC - state.stressRemainingSec).toFloat() /
                EngineTestHarnessViewModel.STRESS_DURATION_SEC).coerceIn(0f, 1f)
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun EngineHarnessCard(
    card: EngineHarnessCardState,
    cameraAttached: Boolean,
    onTest: () -> Unit,
    onToggleCamera: (Boolean) -> Unit,
    onRemediation: (RemediationAction) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val stateColor = when (card.engineState) {
        EngineState.Running -> ext.statusOk
        EngineState.Starting -> ext.accentCyan
        is EngineState.Degraded -> ext.statusWarn
        EngineState.Idle, EngineState.Stopped -> cs.onSurfaceVariant
    }
    val borderColor = when (card.verdict) {
        HarnessProbeVerdict.FAIL -> ext.statusError
        HarnessProbeVerdict.DEGRADED -> ext.statusWarn
        HarnessProbeVerdict.PASS -> ext.statusOk.copy(alpha = 0.7f)
        HarnessProbeVerdict.RUNNING -> ext.accentCyan
        HarnessProbeVerdict.IDLE -> ext.hudBorder
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = cs.surfaceContainer,
        border = BorderStroke(0.9.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = cs.surfaceContainerHigh,
                    border = BorderStroke(0.6.dp, ext.hudBorder)
                ) {
                    Text(
                        text = card.code,
                        style = MonoNumericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                        color = ext.accentCyan,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }
                Text(
                    text = card.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                StatusPill(
                    text = card.engineState.wireName,
                    color = stateColor
                )
            }

            Text(
                text = card.primaryMetric,
                style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                color = cs.onSurface
            )
            if (card.secondaryMetric.isNotBlank()) {
                Text(
                    text = card.secondaryMetric,
                    style = MonoNumericStyle.copy(fontSize = 11.sp),
                    color = cs.onSurfaceVariant
                )
            }
            if (card.detailNote.isNotBlank()) {
                Text(
                    text = card.detailNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (card.verdict == HarnessProbeVerdict.FAIL) ext.statusError else cs.onSurfaceVariant
                )
            }

            if (card.engineId == EngineId.M3_TRACKING) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "Caméra live (ARCore / VIO)",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurface
                    )
                    Switch(checked = cameraAttached, onCheckedChange = onToggleCamera)
                }
            }

            val degraded = card.engineState as? EngineState.Degraded
            val remediation = degraded?.remediation
            if (remediation != null) {
                OutlinedButton(
                    onClick = { onRemediation(remediation) },
                    modifier = Modifier.height(38.dp)
                ) {
                    Text("Corriger: ${degraded.code.name}", style = MaterialTheme.typography.labelSmall)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val verdictColor = when (card.verdict) {
                    HarnessProbeVerdict.PASS -> ext.statusOk
                    HarnessProbeVerdict.DEGRADED -> ext.statusWarn
                    HarnessProbeVerdict.FAIL -> ext.statusError
                    HarnessProbeVerdict.RUNNING -> ext.accentCyan
                    HarnessProbeVerdict.IDLE -> cs.onSurfaceVariant
                }
                val durationLabel = card.lastDurationMs?.let { " · ${it} ms" }.orEmpty()
                Text(
                    text = "${card.verdict.name}$durationLabel",
                    style = MonoNumericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                    color = verdictColor
                )
                FilledTonalButton(
                    onClick = onTest,
                    enabled = card.verdict != HarnessProbeVerdict.RUNNING,
                    modifier = Modifier.height(40.dp)
                ) {
                    if (card.verdict == HarnessProbeVerdict.RUNNING) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text("Tester Moteur", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(0.8.dp, color.copy(alpha = 0.65f))
    ) {
        Text(
            text = text,
            style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
            color = color,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}
