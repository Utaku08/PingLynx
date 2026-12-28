package io.pinglynx.feature.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.ai.AiApiKeyStore
import com.example.wiprober.engine.ai.LlmBackend
import com.example.wiprober.mapper.engine.AppLanguage
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

/**
 * Read-only ARCore availability card powered by [ArCoreAvailabilityUi] injected from `:app`.
 */
@Composable
fun ArCoreStatusCard(
    status: ArCoreAvailabilityUi,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val statusColor = if (status.available) ext.statusOk else ext.statusWarn

    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.8.dp, ext.hudBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("ARCore (M3 Tracking)", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                Text(status.label, style = MonoNumericStyle.copy(fontSize = 11.sp), color = statusColor)
            }
            Text(status.detail, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
    }
}

/**
 * Reusable AI Assistant settings card.
 * Non-secret fields persist in [MapperSettings]; API keys are stored ONLY via [AiApiKeyStore]
 * (Android Keystore AES-256-GCM) and excluded from JSON backups/exports.
 */
@Composable
fun AiSettingsSectionCard(
    settings: MapperSettings,
    apiKeyStore: AiApiKeyStore,
    onUpdateSettings: ((MapperSettings) -> MapperSettings) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var apiKeyDraft by remember(settings.aiBackend) { mutableStateOf("") }
    var hasStoredKey by remember(settings.aiBackend) { mutableStateOf(apiKeyStore.hasKey(settings.aiBackend)) }
    var keyFeedback by remember(settings.aiBackend) { mutableStateOf<String?>(null) }

    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.8.dp, ext.hudBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("PingLynx AI & Confidentialité", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
            Text("Fournisseur IA", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LlmBackend.entries.forEach { b ->
                    FilterChip(
                        selected = settings.aiBackend == b,
                        onClick = { onUpdateSettings { it.copy(aiBackend = b) } },
                        label = { Text(backendShortLabel(b), style = MaterialTheme.typography.labelSmall) }
                    )
                }
            }

            if (settings.aiBackend == LlmBackend.OLLAMA_LOCAL || settings.aiBackend == LlmBackend.OPENAI_COMPATIBLE_BYOK) {
                var urlDraft by remember(settings.ollamaBaseUrl) { mutableStateOf(settings.ollamaBaseUrl) }
                OutlinedTextField(
                    value = urlDraft,
                    onValueChange = { urlDraft = it; onUpdateSettings { cur -> cur.copy(ollamaBaseUrl = it.trim()) } },
                    label = {
                        Text(if (settings.aiBackend == LlmBackend.OLLAMA_LOCAL) "URL Ollama LAN (RFC1918)" else "URL OpenAI-compatible (HTTPS)")
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (settings.aiBackend != LlmBackend.LOCAL_EXPERT_ONLY) {
                var modelDraft by remember(settings.aiModelName) { mutableStateOf(settings.aiModelName) }
                OutlinedTextField(
                    value = modelDraft,
                    onValueChange = { modelDraft = it; onUpdateSettings { cur -> cur.copy(aiModelName = it.trim()) } },
                    label = { Text("Nom du modèle (ex: llama3.2, gemini-2.5-flash)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Clé API (Android Keystore AES-256-GCM uniquement · exclue des backups JSON)",
                    style = MonoNumericStyle.copy(fontSize = 10.sp),
                    color = ext.accentEmerald
                )
                OutlinedTextField(
                    value = apiKeyDraft,
                    onValueChange = { apiKeyDraft = it; keyFeedback = null },
                    label = { Text(if (hasStoredKey) "Remplacer la clé enregistrée" else "Saisir clé API") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (apiKeyDraft.isNotBlank()) {
                                apiKeyStore.saveKey(settings.aiBackend, apiKeyDraft)
                                apiKeyDraft = ""
                                hasStoredKey = apiKeyStore.hasKey(settings.aiBackend)
                                keyFeedback = "Clé chiffrée dans le Keystore."
                            }
                        },
                        enabled = apiKeyDraft.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) { Text("Enregistrer") }
                    OutlinedButton(
                        onClick = {
                            apiKeyStore.deleteKey(settings.aiBackend)
                            hasStoredKey = apiKeyStore.hasKey(settings.aiBackend)
                            keyFeedback = "Clé supprimée."
                        },
                        enabled = hasStoredKey,
                        modifier = Modifier.weight(1f)
                    ) { Text("Supprimer") }
                }
                keyFeedback?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = ext.statusOk) }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Anonymiser MAC/IP avant envoi", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Switch(
                    checked = settings.aiAnonymizeIdentifiers || settings.aiBackend.isCloud,
                    enabled = !settings.aiBackend.isCloud,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(aiAnonymizeIdentifiers = v) } }
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Exécuter les sondes locales automatiquement", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Switch(
                    checked = settings.aiAutoRunTools,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(aiAutoRunTools = v) } }
                )
            }
        }
    }
}

private fun backendShortLabel(backend: LlmBackend): String = when (backend) {
    LlmBackend.LOCAL_EXPERT_ONLY -> "Offline"
    LlmBackend.OLLAMA_LOCAL -> "Ollama LAN"
    LlmBackend.GEMINI_BYOK -> "Gemini BYOK"
    LlmBackend.OPENAI_COMPATIBLE_BYOK -> "OpenAI BYOK"
}

/**
 * Pro Sysadmin Tools & Language preferences card.
 * All fields are non-secret and safely exportable/backed up via [MapperSettings].
 */
@Composable
fun ProToolsSettingsSectionCard(
    settings: MapperSettings,
    onUpdateSettings: ((MapperSettings) -> MapperSettings) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var transferPortDraft by remember(settings.fileTransferPort) { mutableStateOf(settings.fileTransferPort.toString()) }
    var vaultLockDraft by remember(settings.vaultLockTimeoutSec) { mutableStateOf(settings.vaultLockTimeoutSec.toString()) }
    var sitesIntervalDraft by remember(settings.sitesCheckIntervalMin) { mutableStateOf(settings.sitesCheckIntervalMin.toString()) }
    var sshPortDraft by remember(settings.sshDefaultPort) { mutableStateOf(settings.sshDefaultPort.toString()) }
    var lanAgentDraft by remember(settings.lanAgentUrl) { mutableStateOf(settings.lanAgentUrl) }

    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.8.dp, ext.hudBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Outils Pro, Transfert, Coffre & Langue", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)

            Text("Langue de l'interface", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AppLanguage.entries.forEach { lang ->
                    FilterChip(
                        selected = settings.appLanguage == lang,
                        onClick = { onUpdateSettings { it.copy(appLanguage = lang) } },
                        label = { Text(lang.name, style = MaterialTheme.typography.labelSmall) }
                    )
                }
            }

            Text("Version SNMP par défaut", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1 to "v1", 2 to "v2c", 3 to "v3 USM").forEach { (ver, label) ->
                    FilterChip(
                        selected = settings.snmpDefaultVersion == ver,
                        onClick = { onUpdateSettings { it.copy(snmpDefaultVersion = ver) } },
                        label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = transferPortDraft,
                    onValueChange = { raw ->
                        transferPortDraft = raw.filter(Char::isDigit).take(5)
                        transferPortDraft.toIntOrNull()?.let { p -> onUpdateSettings { it.copy(fileTransferPort = p) } }
                    },
                    label = { Text("Port Transfert") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = sshPortDraft,
                    onValueChange = { raw ->
                        sshPortDraft = raw.filter(Char::isDigit).take(5)
                        sshPortDraft.toIntOrNull()?.let { p -> onUpdateSettings { it.copy(sshDefaultPort = p) } }
                    },
                    label = { Text("Port SSH") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = vaultLockDraft,
                    onValueChange = { raw ->
                        vaultLockDraft = raw.filter(Char::isDigit).take(4)
                        vaultLockDraft.toIntOrNull()?.let { s -> onUpdateSettings { it.copy(vaultLockTimeoutSec = s) } }
                    },
                    label = { Text("Verrou coffre (s)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = sitesIntervalDraft,
                    onValueChange = { raw ->
                        sitesIntervalDraft = raw.filter(Char::isDigit).take(4)
                        sitesIntervalDraft.toIntOrNull()?.let { m -> onUpdateSettings { it.copy(sitesCheckIntervalMin = m) } }
                    },
                    label = { Text("Sites (min >=15)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }

            OutlinedTextField(
                value = lanAgentDraft,
                onValueChange = { raw ->
                    lanAgentDraft = raw
                    onUpdateSettings { it.copy(lanAgentUrl = raw.trim()) }
                },
                label = { Text("URL Agent LAN optionnel") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("PIN 6 chiffres obligatoire (Transfert Wi-Fi)", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Switch(
                    checked = settings.fileTransferRequirePin,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(fileTransferRequirePin = v) } }
                )
            }
        }
    }
}
