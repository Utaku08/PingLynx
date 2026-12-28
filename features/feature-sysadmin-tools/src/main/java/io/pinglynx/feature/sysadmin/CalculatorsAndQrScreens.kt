package io.pinglynx.feature.sysadmin

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale

private enum class QrTab(val label: String) { GENERATE("Générer"), SCAN("Scanner") }

/** Pure Compose M3 VLSM / PoE / RF calculators screen driven by [SysadminUtilitiesUiState]. */
@Composable
fun SysadminCalculatorsScreen(
    state: SysadminUtilitiesUiState,
    onSelectTab: (SysadminCalcTab) -> Unit,
    onComputeVlsm: (String) -> Unit,
    onComputePoe: (String, Double, List<Double>) -> Unit,
    onComputeRf: (Double, Double) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    var cidr by remember { mutableStateOf("192.168.10.0/24") }
    var poeStandard by remember { mutableStateOf("802.3at (PoE+)") }
    var poeBudget by remember { mutableStateOf("120") }
    var poeLoads by remember { mutableStateOf("15.4, 22, 18.5") }
    var rfDist by remember { mutableStateOf("50") }
    var rfFreq by remember { mutableStateOf("5180") }

    Column(modifier.fillMaxSize()) {
        SysadminTopBar(title = "Calculateurs VLSM / PoE / RF", subtitle = "100% offline", onBack = onBack)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SysadminCalcTab.entries.forEach { t ->
                FilterChip(state.calcTab == t, { onSelectTab(t) }, { Text(t.label) })
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when (state.calcTab) {
                SysadminCalcTab.VLSM -> item {
                    SysadminSectionCard("Sous-réseaux VLSM / CIDR") {
                        OutlinedTextField(cidr, { cidr = it }, label = { Text("CIDR (ex: 192.168.10.0/24)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Button(onClick = { onComputeVlsm(cidr) }, modifier = Modifier.fillMaxWidth()) { Text("Calculer") }
                        state.calcError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                        state.vlsmResult?.let { r ->
                            HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                            Text("Réseau : ${r.network}/${r.prefix}  ·  Masque : ${r.mask}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary)
                            Text("Hôtes : ${r.firstHost} – ${r.lastHost} (${r.usableHosts} utiles)", style = MonoNumericStyle.copy(fontSize = 11.sp))
                            Text("Broadcast : ${r.broadcast}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                        }
                    }
                }
                SysadminCalcTab.POE -> item {
                    SysadminSectionCard("Budget PoE") {
                        OutlinedTextField(poeStandard, { poeStandard = it }, label = { Text("Norme PoE") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(poeBudget, { poeBudget = it }, label = { Text("Budget (W)") }, singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedTextField(poeLoads, { poeLoads = it }, label = { Text("Charges (W, virgules)") }, singleLine = true, modifier = Modifier.weight(1.5f))
                        }
                        Button(
                            onClick = {
                                val budget = poeBudget.toDoubleOrNull() ?: 0.0
                                val loads = poeLoads.split(",").mapNotNull { it.trim().toDoubleOrNull() }
                                onComputePoe(poeStandard.trim(), budget, loads)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Calculer") }
                        state.calcError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                        state.poeResult?.let { r ->
                            HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                            LinearProgressIndicator(
                                progress = { (r.utilizationPct / 100.0).toFloat().coerceIn(0f, 1f) },
                                color = if (r.overloaded) ext.statusError else ext.statusOk,
                                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                            )
                            Text(
                                String.format(Locale.US, "%s : %.1f / %.1f W (%.1f %%) · Restant : %.1f W", r.standard, r.usedWatts, r.budgetWatts, r.utilizationPct, r.remainingWatts),
                                style = MonoNumericStyle.copy(fontSize = 11.sp),
                                color = if (r.overloaded) ext.statusError else ext.statusOk
                            )
                        }
                    }
                }
                SysadminCalcTab.RF -> item {
                    SysadminSectionCard("Bilan RF & Zone de Fresnel") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(rfDist, { rfDist = it }, label = { Text("Distance (m)") }, singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedTextField(rfFreq, { rfFreq = it }, label = { Text("Fréquence (MHz)") }, singleLine = true, modifier = Modifier.weight(1f))
                        }
                        Button(
                            onClick = {
                                val d = rfDist.toDoubleOrNull() ?: 0.0
                                val f = rfFreq.toDoubleOrNull() ?: 0.0
                                onComputeRf(d, f)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Calculer") }
                        state.calcError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                        state.rfResult?.let { r ->
                            HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                            Text(
                                String.format(Locale.US, "FSPL : %.2f dB  ·  Fresnel F1 : %.2f m", r.fsplDb, r.fresnelZone1Meters),
                                style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                                color = cs.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Pure Compose M3 offline Wi-Fi QR generator/parser screen.
 * Consumes matrix emitted by [SysadminUtilitiesViewModel] (backed by [WifiQrMatrixEncoder]).
 * Accepts an optional [cameraPreview] slot injected by `:app` — zero camera library dependency here.
 */
@Composable
fun WifiQrScreen(
    state: SysadminUtilitiesUiState,
    initialSsid: String = "",
    cameraPreview: (@Composable (Modifier) -> Unit)? = null,
    onEncode: (WifiQrPayload) -> Unit,
    onParse: (String) -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    var tab by remember { mutableStateOf(QrTab.GENERATE) }
    var ssid by remember(initialSsid) { mutableStateOf(initialSsid.ifBlank { state.qrPayload?.ssid.orEmpty() }) }
    var security by remember { mutableStateOf(state.qrPayload?.security ?: WifiQrSecurity.WPA) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var hidden by remember { mutableStateOf(false) }
    var scanInput by remember { mutableStateOf("") }

    Column(modifier.fillMaxSize()) {
        SysadminTopBar(title = "Wi-Fi QR (Offline)", subtitle = "Modèle 2 V1–V6 • Mots de passe masqués", onBack = onBack)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            QrTab.entries.forEach { t -> FilterChip(tab == t, { tab = t }, { Text(t.label) }) }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (tab) {
                QrTab.GENERATE -> item {
                    SysadminSectionCard("Générer un QR Wi-Fi") {
                        OutlinedTextField(ssid, { ssid = it }, label = { Text("SSID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            WifiQrSecurity.entries.forEach { sec ->
                                FilterChip(security == sec, { security = sec }, { Text(sec.name, style = MaterialTheme.typography.labelSmall) })
                            }
                        }
                        if (security != WifiQrSecurity.NOPASS) {
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                label = { Text("Mot de passe") },
                                singleLine = true,
                                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton({ showPassword = !showPassword }) {
                                        Icon(if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Afficher")
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text("Réseau masqué (H:true)", style = MaterialTheme.typography.bodySmall)
                            Switch(hidden, { hidden = it })
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = ssid.isNotBlank(),
                                onClick = { onEncode(WifiQrPayload(ssid.trim(), password, security, hidden)) },
                                modifier = Modifier.weight(1f)
                            ) { Text("Générer") }
                            OutlinedButton(onClick = { password = ""; onClear() }) { Text("Effacer") }
                        }
                        state.qrError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ext.statusError) }
                        if (state.qrMatrix.isNotEmpty()) {
                            Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), Alignment.Center) {
                                QrMatrixCanvas(
                                    matrix = state.qrMatrix,
                                    modifier = Modifier.size(210.dp).clip(RoundedCornerShape(8.dp)).background(Color.White).padding(10.dp)
                                )
                            }
                        }
                        state.qrRedactedPreview?.let { redacted ->
                            Text(redacted, style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                        }
                    }
                }
                QrTab.SCAN -> item {
                    SysadminSectionCard("Scanner / Décoder") {
                        if (cameraPreview != null) {
                            cameraPreview(Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(8.dp)))
                        } else {
                            Surface(
                                color = cs.surfaceContainerHigh,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth().height(100.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(12.dp)) {
                                    Text("Aperçu caméra optionnel injecté par :app.", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                }
                            }
                        }
                        OutlinedTextField(
                            value = scanInput,
                            onValueChange = { scanInput = it },
                            label = { Text("Payload WIFI:T:...;S:...;P:...;;") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            enabled = scanInput.isNotBlank(),
                            onClick = { onParse(scanInput.trim()) },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Décoder") }
                        state.qrError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ext.statusError) }
                        state.qrPayload?.let { cfg ->
                            Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("SSID : ${cfg.ssid}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Text("Auth : ${cfg.security.name} · Masqué : ${if (cfg.hidden) "Oui" else "Non"}", style = MonoNumericStyle.copy(fontSize = 11.sp))
                                    Text("Clé : ${if (cfg.password.isEmpty()) "(aucune)" else "•••• (${cfg.password.length} car.)"}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Pure Compose Canvas renderer for QR Code boolean matrix produced by [WifiQrMatrixEncoder]. */
@Composable
fun QrMatrixCanvas(matrix: List<BooleanArray>, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val n = matrix.size
        if (n <= 0) return@Canvas
        val cell = minOf(size.width, size.height) / n
        drawRect(Color.White)
        for (r in 0 until n) {
            val row = matrix[r]
            for (c in row.indices) {
                if (row[c]) {
                    drawRect(Color.Black, Offset(c * cell, r * cell), Size(cell + 0.4f, cell + 0.4f))
                }
            }
        }
    }
}
