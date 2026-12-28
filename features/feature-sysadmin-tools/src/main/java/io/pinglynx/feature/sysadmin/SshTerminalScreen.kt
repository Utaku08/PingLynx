package io.pinglynx.feature.sysadmin

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

/**
 * Pure Compose M3 dark monospace SSH/Telnet terminal with quick keys,
 * saved profile chips (metadata only, zero persisted password in UI), and SHA-256 host-key dialog.
 */
@Composable
fun SshTerminalScreen(
    state: SysadminSessionUiState,
    initialHost: String = "",
    savedProfiles: List<SshConnectionRequest> = emptyList(),
    onConnect: (SshConnectionRequest) -> Unit,
    onRespondHostKey: (Boolean) -> Unit,
    onSendCommand: (String) -> Unit,
    onDisconnect: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    var useTelnet by remember { mutableStateOf(false) }
    var host by remember(initialHost) { mutableStateOf(initialHost.ifBlank { state.sshHost }) }
    var port by remember { mutableStateOf(state.sshPort.toString()) }
    var username by remember { mutableStateOf(state.sshUsername.ifBlank { "admin" }) }
    var secret by remember { mutableStateOf("") }
    var authMode by remember { mutableStateOf(SshAuthMode.PASSWORD) }
    var showSecret by remember { mutableStateOf(false) }
    var command by remember { mutableStateOf("") }
    var ctrlArmed by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    val isConnected = state.sshState == SshSessionState.CONNECTED
    val isConnecting = state.sshState == SshSessionState.CONNECTING

    LaunchedEffect(state.sshBuffer.size) {
        if (state.sshBuffer.isNotEmpty()) listState.animateScrollToItem(state.sshBuffer.lastIndex)
    }

    Column(modifier.fillMaxSize().background(cs.background)) {
        SysadminTopBar(
            title = "Terminal SSH / Telnet",
            subtitle = state.sshError ?: state.sshState.name,
            onBack = {
                if (isConnected || isConnecting) onDisconnect()
                onBack()
            },
            trailing = {
                IconButton(onClick = { if (state.sshBuffer.isNotEmpty()) clipboard.setText(AnnotatedString(state.sshBuffer.joinToString("\n") { it.text })) }) {
                    Icon(Icons.Rounded.ContentCopy, "Copier sortie", Modifier.size(18.dp))
                }
                if (isConnected || isConnecting) IconButton(onClick = onDisconnect) { Icon(Icons.Rounded.LinkOff, "Déconnecter", tint = ext.statusError) }
            }
        )

        if (!isConnected) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(!useTelnet, { useTelnet = false; port = "22" }, { Text("SSH (chiffré)") })
                    FilterChip(useTelnet, { useTelnet = true; port = "23" }, { Text("Telnet (clair)") })
                    if (!useTelnet) {
                        FilterChip(
                            selected = authMode == SshAuthMode.KEY,
                            onClick = { authMode = if (authMode == SshAuthMode.KEY) SshAuthMode.PASSWORD else SshAuthMode.KEY },
                            label = { Text(if (authMode == SshAuthMode.KEY) "Clé SSH" else "Mot de passe") }
                        )
                    }
                }
                if (savedProfiles.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        savedProfiles.forEach { p ->
                            AssistChip(
                                onClick = {
                                    host = p.host
                                    port = p.port.toString()
                                    username = p.username
                                    authMode = p.authMode
                                    useTelnet = p.port == 23
                                    secret = ""
                                },
                                label = { Text("${p.username}@${p.host}:${p.port}", style = MonoNumericStyle.copy(fontSize = 10.sp)) },
                                leadingIcon = { Icon(Icons.Rounded.Key, null, Modifier.size(14.dp)) }
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(host, { host = it }, label = { Text("Hôte / IP") }, singleLine = true, modifier = Modifier.weight(2f))
                    OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true, modifier = Modifier.weight(0.8f))
                }
                if (!useTelnet) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(username, { username = it }, label = { Text("Utilisateur") }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(
                            value = secret,
                            onValueChange = { secret = it },
                            label = { Text(if (authMode == SshAuthMode.KEY) "Passphrase / Clé" else "Mot de passe") },
                            singleLine = true,
                            visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton({ showSecret = !showSecret }) {
                                    Icon(if (showSecret) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Afficher", Modifier.size(18.dp))
                                }
                            },
                            modifier = Modifier.weight(1.2f)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), Arrangement.End) {
                    Button(
                        enabled = host.isNotBlank() && (useTelnet || username.isNotBlank()) && !isConnecting,
                        onClick = {
                            val parsedPort = port.toIntOrNull() ?: if (useTelnet) 23 else 22
                            val req = SshConnectionRequest(
                                host = host.trim(),
                                port = parsedPort,
                                username = if (useTelnet) "telnet" else username.trim(),
                                secret = secret,
                                authMode = authMode
                            )
                            secret = ""
                            onConnect(req)
                        }
                    ) {
                        if (isConnecting) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = cs.onPrimary)
                            Spacer(Modifier.width(6.dp))
                        } else {
                            Icon(Icons.Rounded.PlayArrow, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                        }
                        Text("Connecter")
                    }
                }
            }
        }

        // Dark monospace console surface
        Surface(
            color = Color(0xFF06090D),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(0.8.dp, ext.hudBorder),
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            SelectionContainer {
                if (state.sshBuffer.isEmpty()) {
                    Text(
                        text = "PingLynx Term ready.\nConnect via SSH (SHA-256 pin + Keystore) or Telnet.\n",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = Color(0xFFD1F7E5),
                        modifier = Modifier.fillMaxSize().padding(10.dp)
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(10.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(state.sshBuffer, key = { it.id }) { line ->
                            Text(
                                text = line.text,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = if (line.isError) ext.statusError else Color(0xFFD1F7E5)
                            )
                        }
                    }
                }
            }
        }

        // Quick keys row
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(ctrlArmed, { ctrlArmed = !ctrlArmed }, { Text("Ctrl", style = MonoNumericStyle.copy(fontSize = 11.sp)) })
            SshQuickKey("Tab") { onSendCommand("\t") }
            SshQuickKey("Esc") { onSendCommand("\u001B") }
            SshQuickKey("Ctrl+C") { onSendCommand("\u0003") }
            SshQuickKey("↑") { onSendCommand("\u001B[A") }
            SshQuickKey("↓") { onSendCommand("\u001B[B") }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = command,
                onValueChange = { command = it },
                placeholder = { Text("Commande (ex: uname -a)", style = MonoNumericStyle.copy(fontSize = 12.sp)) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                enabled = isConnected && command.isNotBlank(),
                onClick = {
                    val text = command
                    command = ""
                    if (ctrlArmed && text.length == 1) {
                        val code = text[0].uppercaseChar().code and 0x1F
                        ctrlArmed = false
                        onSendCommand(code.toChar().toString())
                    } else {
                        onSendCommand(text)
                    }
                }
            ) {
                Icon(Icons.AutoMirrored.Rounded.Send, "Envoyer", tint = cs.primary)
            }
        }
    }

    state.sshChallenge?.let { ch ->
        AlertDialog(
            onDismissRequest = { onRespondHostKey(false) },
            title = {
                Text(
                    text = if (ch.isMismatch) "Clé hôte MODIFIÉE !" else "Vérifier l'empreinte SSH",
                    color = if (ch.isMismatch) ext.statusError else cs.onSurface
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${ch.host}:${ch.port}", style = MaterialTheme.typography.bodySmall)
                    Text(ch.fingerprintSha256, style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary)
                    if (ch.isMismatch) {
                        Text(
                            "Alerte sécurité : cette empreinte diffère de la clé enregistrée. Connexion refusée par défaut.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.statusError
                        )
                    }
                }
            },
            confirmButton = {
                if (!ch.isMismatch) {
                    Button(onClick = { onRespondHostKey(true) }) { Text("Faire confiance") }
                }
            },
            dismissButton = {
                TextButton(onClick = { onRespondHostKey(false) }) { Text("Refuser") }
            }
        )
    }
}

@Composable
private fun SshQuickKey(label: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
        modifier = Modifier.height(34.dp)
    ) {
        Text(label, style = MonoNumericStyle.copy(fontSize = 11.sp))
    }
}
