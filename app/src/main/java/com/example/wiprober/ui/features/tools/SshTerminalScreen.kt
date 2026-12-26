package com.example.wiprober.ui.features.tools

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.tools.*
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.launch

/**
 * Dark monospace SSH / Telnet terminal screen with quick keys (`Ctrl`/`Tab`/`Esc`/`↑`/`↓`),
 * copy buffer, Keystore-encrypted profile shortcuts, and SHA-256 host-key pinning dialog.
 */
@Composable
fun SshTerminalScreen(
    initialHost: String = "",
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    val knownHosts = remember(ctx) { SharedPreferencesKnownHostStore(ctx) }
    val profileStore = remember(ctx) { AndroidKeystoreSshProfileStore(ctx) }
    val engine = remember(knownHosts) { SshTelnetClientEngine(knownHosts) }

    var protocol by remember { mutableStateOf(TerminalProtocol.SSH) }
    var host by remember { mutableStateOf(initialHost) }
    var port by remember { mutableStateOf("22") }
    var username by remember { mutableStateOf("admin") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var saveProfile by remember { mutableStateOf(false) }
    var command by remember { mutableStateOf("") }
    var ctrlArmed by remember { mutableStateOf(false) }

    var activeHandle by remember { mutableStateOf<TerminalSessionHandle?>(null) }
    val sessionState by activeHandle?.state?.collectAsState() ?: remember { mutableStateOf(TerminalSessionState.IDLE) }
    val sessionError by activeHandle?.lastError?.collectAsState() ?: remember { mutableStateOf<String?>(null) }
    val transcript = remember { mutableStateOf("") }
    val scrollState = rememberScrollState()

    var pendingChallenge by remember { mutableStateOf<HostKeyChallenge?>(null) }
    var challengeFuture by remember { mutableStateOf<CompletableFuture<HostKeyDecision>?>(null) }
    var savedProfiles by remember { mutableStateOf(profileStore.listProfiles()) }

    DisposableEffect(Unit) { onDispose { activeHandle?.close() } }

    LaunchedEffect(activeHandle) {
        val h = activeHandle ?: return@LaunchedEffect
        h.output.collect { chunk ->
            transcript.value = (transcript.value + chunk).takeLast(32_000)
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    fun startSession() {
        activeHandle?.close()
        transcript.value = ""
        val portInt = port.toIntOrNull() ?: if (protocol == TerminalProtocol.SSH) 22 else 23
        val req = SshConnectRequest(
            protocol = protocol,
            host = host.trim(),
            port = portInt,
            username = username.trim(),
            authMode = if (protocol == TerminalProtocol.SSH) SshAuthMode.PASSWORD else SshAuthMode.NONE,
            secret = SshProfileSecret(password = password)
        )
        if (saveProfile && host.isNotBlank()) {
            profileStore.saveProfile(
                SshProfileMeta(label = "${username.ifBlank { "term" }}@$host", protocol = protocol, host = host.trim(), port = portInt, username = username.trim()),
                SshProfileSecret(password = password)
            )
            savedProfiles = profileStore.listProfiles()
        }
        activeHandle = engine.connect(req) { challenge ->
            val future = CompletableFuture<HostKeyDecision>()
            challengeFuture = future
            pendingChallenge = challenge
            runCatching { future.get() }.getOrDefault(HostKeyDecision.REJECT)
        }
    }

    Column(modifier.fillMaxSize().background(cs.background)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { activeHandle?.close(); onBack() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour") }
            Column(Modifier.weight(1f)) {
                Text("Terminal SSH / Telnet", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text(
                    sessionError ?: sessionState.name,
                    style = MonoNumericStyle.copy(fontSize = 10.sp),
                    color = when (sessionState) {
                        TerminalSessionState.CONNECTED -> ext.statusOk
                        TerminalSessionState.ERROR -> ext.statusError
                        TerminalSessionState.CONNECTING -> ext.statusWarn
                        else -> cs.onSurfaceVariant
                    }
                )
            }
            IconButton({ if (transcript.value.isNotEmpty()) clipboard.setText(AnnotatedString(transcript.value)) }) {
                Icon(Icons.Rounded.ContentCopy, "Copier sortie", Modifier.size(18.dp))
            }
            if (sessionState == TerminalSessionState.CONNECTED || sessionState == TerminalSessionState.CONNECTING) {
                IconButton({ activeHandle?.close() }) { Icon(Icons.Rounded.LinkOff, "Déconnecter", tint = ext.statusError) }
            }
        }

        if (sessionState != TerminalSessionState.CONNECTED) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(protocol == TerminalProtocol.SSH, { protocol = TerminalProtocol.SSH; port = "22" }, { Text("SSH (chiffré)") })
                    FilterChip(protocol == TerminalProtocol.TELNET, { protocol = TerminalProtocol.TELNET; port = "23" }, { Text("Telnet (clair)") })
                }
                if (savedProfiles.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        savedProfiles.forEach { p ->
                            AssistChip(
                                onClick = {
                                    protocol = p.protocol; host = p.host; port = p.port.toString(); username = p.username
                                    password = profileStore.loadSecret(p.id)?.password.orEmpty()
                                },
                                label = { Text(p.label, style = MonoNumericStyle.copy(fontSize = 10.sp)) },
                                leadingIcon = { Icon(Icons.Rounded.Key, null, Modifier.size(14.dp)) }
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(host, { host = it }, label = { Text("Hôte / IP") }, singleLine = true, modifier = Modifier.weight(2f))
                    OutlinedTextField(port, { port = it.filter(Char::isDigit) }, label = { Text("Port") }, singleLine = true, modifier = Modifier.weight(0.8f))
                }
                if (protocol == TerminalProtocol.SSH) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(username, { username = it }, label = { Text("Utilisateur") }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Mot de passe") },
                            singleLine = true,
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton({ showPassword = !showPassword }) {
                                    Icon(if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Afficher", Modifier.size(18.dp))
                                }
                            },
                            modifier = Modifier.weight(1.2f)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(saveProfile, { saveProfile = it })
                        Text("Mémoriser (Keystore AES-256)", style = MaterialTheme.typography.labelSmall)
                    }
                    Button(onClick = { startSession() }, enabled = host.isNotBlank()) {
                        Icon(Icons.Rounded.PlayArrow, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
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
                Text(
                    text = transcript.value.ifEmpty { "PingLynx Term ready.\nConnect via SSH (JSch BSD + SHA-256 pin) or Telnet.\n" },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = Color(0xFFD1F7E5),
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState).padding(10.dp)
                )
            }
        }

        // Quick keys row: Ctrl / Tab / Esc / ↑ / ↓
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(ctrlArmed, { ctrlArmed = !ctrlArmed }, { Text("Ctrl", style = MonoNumericStyle.copy(fontSize = 11.sp)) })
            QuickKeyButton("Tab") { scope.launch { activeHandle?.sendRaw(byteArrayOf(0x09)) } }
            QuickKeyButton("Esc") { scope.launch { activeHandle?.sendRaw(byteArrayOf(0x1B)) } }
            QuickKeyButton("Ctrl+C") { scope.launch { activeHandle?.sendRaw(byteArrayOf(0x03)) } }
            QuickKeyButton("↑") { scope.launch { activeHandle?.sendRaw(byteArrayOf(0x1B, 0x5B, 0x41)) } }
            QuickKeyButton("↓") { scope.launch { activeHandle?.sendRaw(byteArrayOf(0x1B, 0x5B, 0x42)) } }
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
                enabled = sessionState == TerminalSessionState.CONNECTED,
                onClick = {
                    val text = command
                    command = ""
                    scope.launch {
                        if (ctrlArmed && text.length == 1) {
                            val code = text[0].uppercaseChar().code and 0x1F
                            activeHandle?.sendRaw(byteArrayOf(code.toByte()))
                            ctrlArmed = false
                        } else activeHandle?.sendCommand(text)
                    }
                }
            ) { Icon(Icons.AutoMirrored.Rounded.Send, "Envoyer", tint = cs.primary) }
        }
    }

    pendingChallenge?.let { ch ->
        val isMismatch = ch.status == HostKeyStatus.CHANGED_MISMATCH
        AlertDialog(
            onDismissRequest = { challengeFuture?.complete(HostKeyDecision.REJECT); pendingChallenge = null },
            title = { Text(if (isMismatch) "Clé hôte MODIFIÉE !" else "Vérifier l'empreinte SSH", color = if (isMismatch) ext.statusError else cs.onSurface) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${ch.host}:${ch.port} (${ch.keyType})", style = MaterialTheme.typography.bodySmall)
                    Text(ch.sha256Fingerprint, style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary)
                    ch.previousFingerprint?.let { prev ->
                        Text("Précédente : $prev", style = MonoNumericStyle.copy(fontSize = 10.sp), color = ext.statusError)
                    }
                }
            },
            confirmButton = {
                Button({ challengeFuture?.complete(HostKeyDecision.TRUST_AND_SAVE); pendingChallenge = null }) { Text("Faire confiance") }
            },
            dismissButton = {
                TextButton({ challengeFuture?.complete(HostKeyDecision.REJECT); pendingChallenge = null }) { Text("Refuser") }
            }
        )
    }
}

@Composable
private fun QuickKeyButton(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp), modifier = Modifier.height(34.dp)) {
        Text(label, style = MonoNumericStyle.copy(fontSize = 11.sp))
    }
}
