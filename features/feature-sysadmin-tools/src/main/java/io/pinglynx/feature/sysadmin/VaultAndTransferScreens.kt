package io.pinglynx.feature.sysadmin

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.security.SecureRandom
import java.util.Locale
import kotlin.math.log2

private const val PW_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#\$%^&*-_"
private val secureRandom = SecureRandom()

private fun generateStrongPassword(length: Int): String =
    buildString(length) { repeat(length.coerceIn(12, 63)) { append(PW_ALPHABET[secureRandom.nextInt(PW_ALPHABET.length)]) } }

private fun estimateEntropyBits(password: String): Double =
    if (password.isEmpty()) 0.0 else password.length * log2(PW_ALPHABET.length.toDouble())

/** Pure Compose M3 PIN-locked Wi-Fi Vault backed by Keystore port + password generator. */
@Composable
fun WifiVaultScreen(
    state: SysadminSessionUiState,
    onRefresh: () -> Unit,
    onSetupPin: (String) -> Unit,
    onUnlock: (String) -> Unit,
    onLock: () -> Unit,
    onSaveEntry: (VaultEntry, String?) -> Unit,
    onDeleteEntry: (String) -> Unit,
    onRevealSecret: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    var pinInput by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var genLength by remember { mutableFloatStateOf(20f) }
    var generatedPw by remember { mutableStateOf(generateStrongPassword(20)) }
    var revealedId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { onRefresh() }

    Column(modifier.fillMaxSize()) {
        SysadminTopBar(
            title = "Coffre Wi-Fi (AES-256-GCM)",
            subtitle = "Keystore • Jamais exporté",
            onBack = {
                if (state.vaultState == VaultState.UNLOCKED) onLock()
                onBack()
            },
            trailing = {
                if (state.vaultState == VaultState.UNLOCKED) {
                    IconButton(onClick = { revealedId = null; onLock() }) {
                        Icon(Icons.Rounded.Lock, "Verrouiller", tint = ext.statusWarn)
                    }
                }
            }
        )

        if (state.vaultState != VaultState.UNLOCKED) {
            val isSetup = state.vaultState == VaultState.UNINITIALIZED
            Box(Modifier.fillMaxSize().padding(20.dp), Alignment.Center) {
                SysadminSectionCard(if (isSetup) "Créer un code PIN (4–12 chiffres)" else "Déverrouiller le coffre") {
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it.filter(Char::isDigit).take(12) },
                        label = { Text("Code PIN") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth()
                    )
                    state.vaultError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                    Button(
                        enabled = pinInput.length in 4..12,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val pin = pinInput
                            pinInput = ""
                            if (isSetup) onSetupPin(pin) else onUnlock(pin)
                        }
                    ) { Text(if (isSetup) "Activer le coffre" else "Déverrouiller") }
                }
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    SysadminSectionCard("Générateur WPA2/WPA3") {
                        Text(
                            String.format(Locale.US, "Longueur : %d car. (~%.0f bits)", genLength.toInt(), estimateEntropyBits(generatedPw)),
                            style = MonoNumericStyle.copy(fontSize = 11.sp)
                        )
                        Slider(genLength, { genLength = it; generatedPw = generateStrongPassword(it.toInt()) }, valueRange = 12f..63f)
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text(generatedPw, style = MonoNumericStyle.copy(fontSize = 12.sp), color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            IconButton({ generatedPw = generateStrongPassword(genLength.toInt()) }) { Icon(Icons.Rounded.Refresh, "Régénérer", Modifier.size(18.dp)) }
                            IconButton({ clipboard.setText(AnnotatedString(generatedPw)) }) { Icon(Icons.Rounded.ContentCopy, "Copier", Modifier.size(18.dp)) }
                        }
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Text("Entrées (${state.vaultEntries.size})", style = MaterialTheme.typography.labelLarge, color = cs.primary)
                        TextButton({ showAddDialog = true }) {
                            Icon(Icons.Rounded.Add, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Ajouter")
                        }
                    }
                }
                state.vaultError?.let { err ->
                    item { Text(err, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                }
                items(state.vaultEntries, key = { it.id }) { e ->
                    val show = revealedId == e.id && state.revealedSecret != null
                    Surface(
                        color = cs.surfaceContainer,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(0.6.dp, ext.hudBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                Text(e.ssid, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                Text(e.security, style = MonoNumericStyle.copy(fontSize = 9.sp), color = ext.statusOk)
                            }
                            if (e.notes.isNotBlank()) Text(e.notes, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                Text(
                                    text = if (show) state.revealedSecret.orEmpty() else "••••••••••••",
                                    style = MonoNumericStyle.copy(fontSize = 12.sp),
                                    color = if (show) cs.onSurface else cs.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton({
                                    if (show) revealedId = null
                                    else { revealedId = e.id; onRevealSecret(e.id) }
                                }) {
                                    Icon(if (show) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Afficher", Modifier.size(18.dp))
                                }
                                IconButton({
                                    if (show) clipboard.setText(AnnotatedString(state.revealedSecret.orEmpty()))
                                }) { Icon(Icons.Rounded.ContentCopy, "Copier", Modifier.size(18.dp)) }
                                IconButton({
                                    if (revealedId == e.id) revealedId = null
                                    onDeleteEntry(e.id)
                                }) { Icon(Icons.Rounded.DeleteOutline, "Supprimer", Modifier.size(18.dp), tint = ext.statusError) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        var ssid by remember { mutableStateOf("") }
        var pw by remember { mutableStateOf(generatedPw) }
        var note by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Ajouter au coffre") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(ssid, { ssid = it }, label = { Text("SSID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(pw, { pw = it }, label = { Text("Mot de passe") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(note, { note = it }, label = { Text("Note / Lieu (optionnel)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(
                    enabled = ssid.isNotBlank() && pw.isNotEmpty(),
                    onClick = {
                        val entry = VaultEntry(id = "v_${System.nanoTime()}", ssid = ssid.trim(), notes = note.trim())
                        onSaveEntry(entry, pw)
                        showAddDialog = false
                    }
                ) { Text("Enregistrer") }
            },
            dismissButton = { TextButton({ showAddDialog = false }) { Text("Annuler") } }
        )
    }
}

/** Pure Compose M3 LAN HTTP File Transfer screen with rotating 6-digit PIN & lockout indicator. */
@Composable
fun WifiFileTransferScreen(
    state: SysadminSessionUiState,
    defaultSharedPath: String = "",
    onStart: (String, Int) -> Unit,
    onStop: () -> Unit,
    onRotatePin: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val info = state.lanTransfer
    var sharedPath by remember(defaultSharedPath) { mutableStateOf(defaultSharedPath.ifBlank { info.sharedPath }) }
    var port by remember { mutableStateOf(if (info.port > 0) info.port.toString() else "8080") }

    Column(modifier.fillMaxSize()) {
        SysadminTopBar(
            title = "Transfert Wi-Fi LAN",
            subtitle = "IP Wi-Fi privée • PIN 6 chiffres • Cap ${info.maxBytes / (1024 * 1024)} MiB",
            onBack = {
                if (info.state == LanTransferState.RUNNING) onStop()
                onBack()
            }
        )
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                val title = when (info.state) {
                    LanTransferState.RUNNING -> "Serveur ACTIF"
                    LanTransferState.LOCKED_OUT -> "VERROUILLÉ (trop d'échecs PIN)"
                    LanTransferState.ERROR -> "Erreur serveur"
                    LanTransferState.STOPPED -> "Serveur arrêté"
                }
                SysadminSectionCard(title) {
                    if (info.state != LanTransferState.RUNNING) {
                        Text(
                            "Lie le serveur HTTP strictement à l'IP Wi-Fi active (jamais 0.0.0.0). Protégé par PIN rotatif à 6 chiffres.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(sharedPath, { sharedPath = it }, label = { Text("Dossier partagé") }, singleLine = true, modifier = Modifier.weight(2f))
                            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true, modifier = Modifier.weight(0.8f))
                        }
                        info.errorMessage?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                        Button(
                            enabled = sharedPath.isNotBlank() && info.state != LanTransferState.LOCKED_OUT,
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            onClick = { onStart(sharedPath.trim(), port.toIntOrNull() ?: 8080) }
                        ) {
                            Icon(Icons.Rounded.WifiTethering, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Démarrer le partage LAN")
                        }
                    } else {
                        Text("http://${info.bindAddress}:${info.port}", style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = cs.primary)
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text("PIN : ${info.pin}", style = MonoNumericStyle.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold), color = ext.statusOk)
                            OutlinedButton(onClick = onRotatePin) {
                                Icon(Icons.Rounded.Refresh, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Nouveau PIN")
                            }
                        }
                        Text(
                            "Clients actifs : ${info.activeClients}  ·  Échecs PIN : ${info.failedAttempts}",
                            style = MonoNumericStyle.copy(fontSize = 11.sp),
                            color = if (info.failedAttempts > 0) ext.statusWarn else cs.onSurfaceVariant
                        )
                        Button(
                            onClick = onStop,
                            colors = ButtonDefaults.buttonColors(containerColor = ext.statusError, contentColor = Color.White),
                            modifier = Modifier.fillMaxWidth().height(46.dp)
                        ) {
                            Icon(Icons.Rounded.StopCircle, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Arrêt instantané")
                        }
                    }
                }
            }
        }
    }
}
