package com.example.wiprober.ui.features.tools

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.tools.*
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.io.File
import java.util.Locale

/** PIN-locked Android Keystore AES-256-GCM Wi-Fi Password Vault + password generator. */
@Composable
fun WifiVaultScreen(
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    val vault = remember(ctx) { WifiPasswordVault(AndroidKeystoreVaultBackend(ctx)) }
    var isPinSet by remember { mutableStateOf(vault.isPinConfigured()) }
    var unlocked by remember { mutableStateOf(vault.isUnlocked()) }
    var pinInput by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf(vault.listEntries().orEmpty()) }
    var visibleIds by remember { mutableStateOf(setOf<String>()) }

    var showAddDialog by remember { mutableStateOf(false) }
    var genLength by remember { mutableFloatStateOf(20f) }
    var generatedPw by remember { mutableStateOf(WifiPasswordGenerator.generatePassword(20)) }

    DisposableEffect(Unit) { onDispose { vault.lock() } }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { vault.lock(); onBack() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour") }
            Column(Modifier.weight(1f)) {
                Text("Coffre Wi-Fi (AES-256-GCM)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text("Android Keystore • PBKDF2 120k • Jamais exporté", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
            }
            if (unlocked) {
                IconButton({ vault.lock(); unlocked = false; entries = emptyList(); visibleIds = emptySet() }) {
                    Icon(Icons.Rounded.Lock, "Verrouiller", tint = ext.statusWarn)
                }
            }
        }

        if (!unlocked) {
            Box(Modifier.fillMaxSize().padding(20.dp), Alignment.Center) {
                ToolSectionCard(if (isPinSet) "Déverrouiller le coffre" else "Créer un code PIN (4–12 chiffres)") {
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it.filter(Char::isDigit).take(12); pinError = null },
                        label = { Text("Code PIN") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth()
                    )
                    pinError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                    Button(
                        enabled = WifiPasswordVault.isValidPin(pinInput),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (!isPinSet) {
                                if (vault.configurePin(pinInput) && vault.unlock(pinInput)) {
                                    isPinSet = true; unlocked = true; entries = vault.listEntries().orEmpty(); pinInput = ""
                                } else pinError = "Échec création PIN"
                            } else {
                                if (vault.unlock(pinInput)) {
                                    unlocked = true; entries = vault.listEntries().orEmpty(); pinInput = ""
                                } else {
                                    val wait = vault.remainingLockoutMs() / 1000L
                                    pinError = if (wait > 0) "Bloqué (${wait}s)" else "PIN incorrect"
                                }
                            }
                        }
                    ) { Text(if (isPinSet) "Déverrouiller" else "Activer le coffre") }
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    ToolSectionCard("Générateur de mot de passe WPA2/WPA3") {
                        Text("Longueur : ${genLength.toInt()} car. (~${String.format(Locale.US, "%.0f", WifiPasswordGenerator.estimateEntropyBits(generatedPw))} bits)", style = MonoNumericStyle.copy(fontSize = 11.sp))
                        Slider(genLength, { genLength = it; generatedPw = WifiPasswordGenerator.generatePassword(it.toInt()) }, valueRange = 12f..63f)
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text(generatedPw, style = MonoNumericStyle.copy(fontSize = 12.sp), color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            IconButton({ generatedPw = WifiPasswordGenerator.generatePassword(genLength.toInt()) }) { Icon(Icons.Rounded.Refresh, "Régénérer", Modifier.size(18.dp)) }
                            IconButton({ clipboard.setText(AnnotatedString(generatedPw)) }) { Icon(Icons.Rounded.ContentCopy, "Copier", Modifier.size(18.dp)) }
                        }
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Text("Entrées sauvegardées (${entries.size})", style = MaterialTheme.typography.labelLarge, color = cs.primary)
                        TextButton({ showAddDialog = true }) { Icon(Icons.Rounded.Add, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Ajouter") }
                    }
                }
                items(entries, key = { it.id }) { e ->
                    val show = e.id in visibleIds
                    Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.6.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                Text(e.ssid, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                Text(e.security, style = MonoNumericStyle.copy(fontSize = 9.sp), color = ext.statusOk)
                            }
                            if (e.locationNote.isNotBlank()) Text(e.locationNote, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                Text(if (show) e.password else "••••••••••••", style = MonoNumericStyle.copy(fontSize = 12.sp), color = if (show) cs.onSurface else cs.onSurfaceVariant, modifier = Modifier.weight(1f))
                                IconButton({ visibleIds = if (show) visibleIds - e.id else visibleIds + e.id }) {
                                    Icon(if (show) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Afficher", Modifier.size(18.dp))
                                }
                                IconButton({ clipboard.setText(AnnotatedString(e.password)) }) { Icon(Icons.Rounded.ContentCopy, "Copier", Modifier.size(18.dp)) }
                                IconButton({ vault.deleteEntry(e.id); entries = vault.listEntries().orEmpty() }) { Icon(Icons.Rounded.DeleteOutline, "Supprimer", Modifier.size(18.dp), tint = ext.statusError) }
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
                Button(enabled = ssid.isNotBlank() && pw.isNotEmpty(), onClick = {
                    vault.upsertEntry(VaultWifiEntry(ssid = ssid.trim(), password = pw, locationNote = note.trim()))
                    entries = vault.listEntries().orEmpty(); showAddDialog = false
                }) { Text("Enregistrer") }
            },
            dismissButton = { TextButton({ showAddDialog = false }) { Text("Annuler") } }
        )
    }
}

/** Searchable offline guide of 55+ router default credentials & admin portals (BE/EU/Global). */
@Composable
fun RouterGuideScreen(
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var query by remember { mutableStateOf("") }
    var region by remember { mutableStateOf<String?>(null) }
    val regions = listOf("BE", "FR", "EU", "CH", "GLOBAL")
    val entries = remember(query, region) { RouterDefaultGuideRepository.search(query, region) }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour") }
            Column(Modifier.weight(1f)) {
                Text("Guide Routeurs (${RouterDefaultGuideRepository.ENTRIES.size}+)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text("100% offline • Proximus, VOO, Orange BE, Ubiquiti, Cisco…", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
            }
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Filtrer marque, modèle ou IP…") },
            leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(18.dp)) },
            singleLine = true,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(region == null, { region = null }, { Text("Toutes") })
            regions.forEach { r -> FilterChip(region == r, { region = if (region == r) null else r }, { Text(r) }) }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entries) { e ->
                Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.6.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text("${e.brand} — ${e.modelOrSeries}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Text(e.regionTag, style = MonoNumericStyle.copy(fontSize = 9.sp), color = cs.primary)
                        }
                        Text("IP : ${e.defaultIp}  ·  URL : ${e.adminUrl}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.primary)
                        Text("User : ${e.username}  ·  Pass : ${e.passwordHint}", style = MonoNumericStyle.copy(fontSize = 10.sp))
                        Text("Reset : ${e.resetTip}", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** Strict Wi-Fi-IP LAN HTTP File Transfer screen with ephemeral 6-digit PIN & offline QR. */
@Composable
fun WifiFileTransferScreen(
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val server = remember { WifiFileTransferServer() }
    val state by server.state.collectAsState()
    var localError by remember { mutableStateOf<String?>(null) }
    val shareDir = remember(ctx) { File(ctx.filesDir, "lan_transfer_share").apply { mkdirs() } }

    DisposableEffect(Unit) { onDispose { server.stop() } }

    val qrMatrix = remember(state.qrPayload) {
        if (state.running && state.qrPayload.isNotEmpty()) runCatching { OfflineQrEncoder.encode(state.qrPayload) }.getOrNull() else null
    }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { server.stop(); onBack() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour") }
            Column(Modifier.weight(1f)) {
                Text("Transfert Wi-Fi LAN", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text("IP Wi-Fi privée stricte • PIN 6 chiffres • Anti-traversal", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
            }
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                ToolSectionCard(if (state.running) "Serveur ACTIF" else "Serveur arrêté") {
                    if (!state.running) {
                        Text(
                            "Démarre un serveur HTTP minimal lié uniquement à votre IP Wi-Fi locale (jamais 0.0.0.0 ni WAN). Un PIN éphémère à 6 chiffres protège l'accès.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                        (localError ?: state.lastError)?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                        Button(
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            onClick = {
                                localError = null
                                server.startOnActiveWifi(ctx, shareDir, port = 8080).onFailure { localError = it.message }
                            }
                        ) { Icon(Icons.Rounded.WifiTethering, null); Spacer(Modifier.width(8.dp)); Text("Démarrer le partage LAN") }
                    } else {
                        Text("URL : ${state.url}", style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = cs.primary)
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text("PIN : ${state.pin}", style = MonoNumericStyle.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold), color = ext.statusOk)
                            OutlinedButton({ server.rotatePin() }) { Icon(Icons.Rounded.Refresh, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Nouveau PIN") }
                        }
                        qrMatrix?.let { m ->
                            Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), Alignment.Center) {
                                Canvas(Modifier.size(180.dp).background(Color.White, RoundedCornerShape(8.dp)).padding(8.dp)) {
                                    val cell = size.width / m.size
                                    for (r in m.indices) for (c in m[r].indices) {
                                        if (m[r][c]) drawRect(Color.Black, Offset(c * cell, r * cell), Size(cell + 0.5f, cell + 0.5f))
                                    }
                                }
                            }
                        }
                        Text("Clients actifs : ${state.activeClients}  ·  ↓ ${state.downloadedCount}  ·  ↑ ${state.uploadedCount}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                        Button(
                            onClick = { server.stop() },
                            colors = ButtonDefaults.buttonColors(containerColor = ext.statusError, contentColor = Color.White),
                            modifier = Modifier.fillMaxWidth().height(46.dp)
                        ) { Icon(Icons.Rounded.StopCircle, null); Spacer(Modifier.width(8.dp)); Text("Arrêt instantané") }
                    }
                }
            }
            item {
                val files = remember(state.uploadedCount, state.running) {
                    shareDir.listFiles()?.filter { it.isFile && !it.name.startsWith(".upload_") }?.sortedBy { it.name.lowercase() }.orEmpty()
                }
                ToolSectionCard("Dossier partagé (${files.size} fichier(s))") {
                    if (files.isEmpty()) Text("Aucun fichier dans le dossier de partage.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    else files.forEach { f ->
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            Text(f.name, style = MonoNumericStyle.copy(fontSize = 11.sp), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text("${f.length() / 1024} KB", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
