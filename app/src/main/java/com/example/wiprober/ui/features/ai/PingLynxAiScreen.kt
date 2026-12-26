package com.example.wiprober.ui.features.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.ai.DiagnoseSeverity
import com.example.wiprober.engine.ai.LlmBackend
import com.example.wiprober.engine.ai.TelemetryCardData
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

private val AI_STARTER_PROMPTS = listOf(
    "Pourquoi mon Wi-Fi est lent ?",
    "Mon réseau est-il sécurisé ?",
    "Analyser mon dernier mapping",
    "Quel canal choisir ?"
)

/**
 * Full-screen PingLynx AI assistant launched from the permanent TopBar AI icon.
 * Shows visible privacy badge, 1-tap MAC/IP anonymizer, starter chips, inline live telemetry cards, and chat history.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PingLynxAiScreen(
    state: PingLynxAiUiState,
    onBack: () -> Unit,
    onInputChange: (String) -> Unit,
    onSend: (String) -> Unit,
    onToggleAnonymize: () -> Unit,
    onClearHistory: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.AutoAwesome, null, tint = ext.accentCyan, modifier = Modifier.size(20.dp))
                        Text("PingLynx AI", style = MaterialTheme.typography.titleMedium)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
                    }
                },
                actions = {
                    PrivacyBackendBadge(state.backend, onClick = onOpenSettings)
                    IconButton(onClick = onClearHistory, enabled = !state.isRunning) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Effacer l'historique")
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            // Privacy & Anonymization bar
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                FilterChip(
                    selected = state.anonymizeIdentifiers || state.backend.isCloud,
                    onClick = { if (!state.backend.isCloud) onToggleAnonymize() },
                    label = {
                        Text(
                            if (state.backend.isCloud) "Anonymisation stricte (Cloud)" else "Anonymiser MAC/IP",
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    leadingIcon = { Icon(Icons.Rounded.Lock, null, modifier = Modifier.size(14.dp)) }
                )
                if (state.isRunning && state.phaseLabel.isNotBlank()) {
                    Text(state.phaseLabel, style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.accentCyan)
                }
            }
            if (state.isRunning) LinearProgressIndicator(Modifier.fillMaxWidth())

            // Starter prompt chips
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AI_STARTER_PROMPTS.forEach { prompt ->
                    Surface(
                        color = cs.surfaceContainerHigh,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(0.8.dp, ext.hudBorder),
                        modifier = Modifier.clickable(enabled = !state.isRunning) { onSend(prompt) }
                    ) {
                        Text(prompt, Modifier.padding(horizontal = 12.dp, vertical = 7.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurface)
                    }
                }
            }

            // Chat timeline + live telemetry cards
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(state.messages, key = { "${it.role}_${it.id}_${it.timestampMs}" }) { msg ->
                    AiChatBubble(msg)
                }
                if (state.liveTelemetryCards.isNotEmpty()) {
                    item("live_cards") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Sondes en cours", style = MaterialTheme.typography.labelSmall, color = ext.accentCyan)
                            state.liveTelemetryCards.forEach { InlineTelemetryCard(it) }
                        }
                    }
                }
                state.errorMessage?.let { err ->
                    item("error") {
                        Surface(
                            color = ext.statusError.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(0.8.dp, ext.statusError.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(err, Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, color = ext.statusError)
                        }
                    }
                }
            }

            // Composer
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = state.inputText,
                    onValueChange = onInputChange,
                    placeholder = { Text("Posez une question réseau...", style = MaterialTheme.typography.bodySmall) },
                    singleLine = true,
                    enabled = !state.isRunning,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = { onSend(state.inputText) },
                    enabled = !state.isRunning && state.inputText.isNotBlank()
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Envoyer", tint = ext.accentCyan)
                }
            }
        }
    }
}

@Composable
private fun PrivacyBackendBadge(backend: LlmBackend, onClick: () -> Unit) {
    val ext = PingLynxThemeTokens.colors
    val (label, color) = when (backend) {
        LlmBackend.LOCAL_EXPERT_ONLY -> "Offline" to ext.statusOk
        LlmBackend.OLLAMA_LOCAL -> "Ollama LAN" to ext.accentCyan
        LlmBackend.GEMINI_BYOK, LlmBackend.OPENAI_COMPATIBLE_BYOK -> "Cloud BYOK" to ext.statusWarn
    }
    Row(
        Modifier.clip(RoundedCornerShape(12.dp))
            .background(color.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Text(label, style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = color)
    }
}

@Composable
private fun AiChatBubble(msg: AiChatMessage) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val isUser = msg.role == AiChatRole.USER
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (!isUser && msg.telemetryCards.isNotEmpty()) {
            msg.telemetryCards.forEach { InlineTelemetryCard(it) }
        }
        Surface(
            color = if (isUser) cs.primaryContainer else cs.surfaceContainer,
            shape = RoundedCornerShape(12.dp),
            border = if (isUser) null else BorderStroke(0.6.dp, ext.hudBorder)
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(msg.text, style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
                if (!isUser && msg.backendUsed != null) {
                    val suffix = if (msg.fellBackToLocal) " · Fallback Offline" else ""
                    Text(
                        "${msg.backendUsed.name}$suffix",
                        style = MonoNumericStyle.copy(fontSize = 10.sp),
                        color = cs.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun InlineTelemetryCard(card: TelemetryCardData) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val color = when (card.severity) {
        DiagnoseSeverity.CRITICAL, DiagnoseSeverity.HIGH -> ext.statusError
        DiagnoseSeverity.MEDIUM -> ext.statusWarn
        else -> ext.accentCyan
    }
    Surface(
        color = color.copy(alpha = 0.08f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(0.7.dp, color.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(card.title, style = MaterialTheme.typography.labelSmall, color = color, fontWeight = FontWeight.Bold)
                Text(card.badge, style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = color)
            }
            if (card.metrics.isNotEmpty()) {
                val line = card.metrics.entries.joinToString(" · ") { "${it.key}: ${it.value}" }
                Text(line, style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
            }
        }
    }
}
