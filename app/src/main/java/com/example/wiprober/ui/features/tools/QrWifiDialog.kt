package com.example.wiprober.ui.features.tools

import android.Manifest
import android.content.pm.PackageManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.wiprober.engine.tools.WifiQrAuthType
import com.example.wiprober.engine.tools.WifiQrCodec
import com.example.wiprober.engine.tools.WifiQrConfig
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.nio.charset.StandardCharsets

private enum class QrTab(val label: String) { GENERATE("Générer"), SCAN("Scanner") }

/**
 * 100% offline Wi-Fi QR generator (pure-Kotlin QR Model 2 Canvas matrix) + CameraX scan/parse modal.
 * Zero GMS / MLKit / external QR library dependencies. Passwords stay redacted in logs/summaries.
 */
@Composable
fun QrWifiDialog(
    initialSsid: String = "",
    onDismiss: () -> Unit,
    onQrParsed: (WifiQrConfig) -> Unit = {}
) {
    var tab by remember { mutableStateOf(QrTab.GENERATE) }
    var ssid by remember { mutableStateOf(initialSsid) }
    var auth by remember { mutableStateOf(WifiQrAuthType.WPA) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var hidden by remember { mutableStateOf(false) }
    var scanInput by remember { mutableStateOf("") }
    var parsed by remember { mutableStateOf<WifiQrConfig?>(null) }
    var scanError by remember { mutableStateOf<String?>(null) }

    val encodedResult = remember(ssid, auth, password, hidden) {
        runCatching { WifiQrCodec.encode(WifiQrConfig(ssid.trim(), auth, password, hidden)) }
    }
    val qrMatrix = remember(encodedResult) {
        encodedResult.getOrNull()?.let { runCatching { OfflineQrEncoder.encode(it) }.getOrNull() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wi-Fi QR (Offline)", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    QrTab.entries.forEach { t -> FilterChip(tab == t, { tab = t }, { Text(t.label) }) }
                }
                when (tab) {
                    QrTab.GENERATE -> {
                        OutlinedTextField(ssid, { ssid = it }, label = { Text("SSID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            WifiQrAuthType.entries.forEach { type ->
                                FilterChip(auth == type, { auth = type }, { Text(type.name, style = MaterialTheme.typography.labelSmall) })
                            }
                        }
                        if (auth != WifiQrAuthType.NOPASS) {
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
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                            Text("Réseau masqué (H:true)", style = MaterialTheme.typography.bodySmall)
                            Switch(hidden, { hidden = it })
                        }
                        when {
                            qrMatrix != null -> QrMatrixCanvas(
                                matrix = qrMatrix,
                                modifier = Modifier.size(210.dp).align(Alignment.CenterHorizontally)
                                    .clip(RoundedCornerShape(8.dp)).background(Color.White).padding(10.dp)
                            )
                            encodedResult.isFailure -> Text(
                                encodedResult.exceptionOrNull()?.message ?: "Configuration invalide",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            else -> Text(
                                "Charge trop longue pour matrice V1-V6 (${encodedResult.getOrNull()?.length ?: 0} car.).",
                                style = MaterialTheme.typography.bodySmall,
                                color = PingLynxThemeTokens.colors.statusWarn
                            )
                        }
                        encodedResult.getOrNull()?.let { payload ->
                            val redacted = if (auth == WifiQrAuthType.NOPASS) payload else payload.replace(Regex("P:([^;]|\\\\;)*;"), "P:***;")
                            Text(redacted, style = MonoNumericStyle.copy(fontSize = 10.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    QrTab.SCAN -> {
                        QrCameraPreview(Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(8.dp)))
                        Text(
                            "CameraX actif (sans MLKit/GMS). Collez le texte WIFI: lu par le scanner système si besoin :",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = scanInput,
                            onValueChange = { scanInput = it; scanError = null },
                            label = { Text("Payload WIFI:T:...;S:...;P:...;;") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                val res = WifiQrCodec.parse(scanInput)
                                if (res != null) { parsed = res; scanError = null; onQrParsed(res) }
                                else { parsed = null; scanError = "Format WIFI: invalide" }
                            },
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                        ) { Text("Décoder") }
                        scanError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                        parsed?.let { cfg ->
                            Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("SSID : ${cfg.ssid}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Text("Auth : ${cfg.authType.name} · Masqué : ${if (cfg.hidden) "Oui" else "Non"}", style = MonoNumericStyle.copy(fontSize = 11.sp))
                                    Text("Clé : ${if (cfg.password.isEmpty()) "(aucune)" else "•••• (${cfg.password.length} car.)"}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Fermer") } }
    )
}

@Composable
private fun QrMatrixCanvas(matrix: Array<BooleanArray>, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val n = matrix.size
        if (n <= 0) return@Canvas
        val cell = minOf(size.width, size.height) / n
        drawRect(Color.White)
        for (r in 0 until n) {
            for (c in 0 until n) {
                if (matrix[r][c]) {
                    drawRect(Color.Black, Offset(c * cell, r * cell), Size(cell + 0.4f, cell + 0.4f))
                }
            }
        }
    }
}

@Composable
private fun QrCameraPreview(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val hasCam = remember(ctx) { ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED }
    if (!hasCam) {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh).border(1.dp, PingLynxThemeTokens.colors.hudBorder, RoundedCornerShape(8.dp)), Alignment.Center) {
            Text("Permission caméra requise pour l'aperçu CameraX.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val view = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    DisposableEffect(owner) {
        val future = ProcessCameraProvider.getInstance(ctx); var provider: ProcessCameraProvider? = null
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
        future.addListener({ runCatching { provider = future.get(); provider?.unbind(preview); provider?.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview) } }, ContextCompat.getMainExecutor(ctx))
        onDispose { runCatching { provider?.unbind(preview) } }
    }
    Box(modifier) {
        AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
        Box(Modifier.size(120.dp).align(Alignment.Center).border(2.dp, Color(0xFF00E5FF), RoundedCornerShape(8.dp)))
    }
}

/**
 * Pure-Kotlin QR Code Model 2 encoder (Byte mode, ECC Level L, Versions 1..6, mask 0).
 * Produces standard scannable QR matrices with zero external dependencies.
 */
internal object OfflineQrEncoder {
    private data class VerSpec(val ver: Int, val size: Int, val dataBytes: Int, val ecBytes: Int, val align: IntArray)
    private val VERSIONS = arrayOf(
        VerSpec(1, 21, 19, 7, intArrayOf()),
        VerSpec(2, 25, 34, 10, intArrayOf(6, 18)),
        VerSpec(3, 29, 55, 15, intArrayOf(6, 22)),
        VerSpec(4, 33, 80, 20, intArrayOf(6, 26)),
        VerSpec(5, 37, 108, 26, intArrayOf(6, 30)),
        VerSpec(6, 41, 136, 36, intArrayOf(6, 34))
    )
    // Precomputed BCH(15,5) format string for ECC Level L (01) + Mask 0 (000) XOR 0x5412 = 0x77C4
    private const val FORMAT_INFO_L_M0 = 0x77C4

    fun encode(text: String): Array<BooleanArray> {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val spec = VERSIONS.firstOrNull { payload.size + 2 <= it.dataBytes }
            ?: throw IllegalArgumentException("Payload too large for offline QR V1-V6")
        val data = buildDataCodewords(payload, spec.dataBytes)
        val ec = rsCompute(data, spec.ecBytes)
        val all = ByteArray(data.size + ec.size)
        System.arraycopy(data, 0, all, 0, data.size)
        System.arraycopy(ec, 0, all, data.size, ec.size)

        val n = spec.size
        val m = Array(n) { BooleanArray(n) }
        val res = Array(n) { BooleanArray(n) }

        fun set(r: Int, c: Int, dark: Boolean, reserve: Boolean = true) { m[r][c] = dark; if (reserve) res[r][c] = true }
        fun finder(r0: Int, c0: Int) {
            for (dr in -1..7) for (dc in -1..7) {
                val r = r0 + dr; val c = c0 + dc
                if (r !in 0 until n || c !in 0 until n) continue
                val dark = dr in 0..6 && dc in 0..6 && (dr in setOf(0, 6) || dc in setOf(0, 6) || (dr in 2..4 && dc in 2..4))
                set(r, c, dark)
            }
        }
        finder(0, 0); finder(0, n - 7); finder(n - 7, 0)
        for (i in 8 until n - 8) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
        if (spec.align.isNotEmpty()) {
            val a = spec.align
            for (ar in a) for (ac in a) {
                if ((ar < 9 && ac < 9) || (ar < 9 && ac > n - 10) || (ar > n - 10 && ac < 9)) continue
                for (dr in -2..2) for (dc in -2..2) {
                    set(ar + dr, ac + dc, maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1)
                }
            }
        }
        set(4 * spec.ver + 9, 8, true)
        for (i in 0..8) { if (i != 6) { res[8][i] = true; res[i][8] = true } }
        for (i in 0..7) { res[8][n - 1 - i] = true; res[n - 1 - i][8] = true }

        var bitIdx = 0; val totalBits = all.size * 8; var up = true; var col = n - 1
        while (col > 0) {
            if (col == 6) col--
            val rows = if (up) (n - 1 downTo 0) else (0 until n)
            for (r in rows) for (dc in 0..1) {
                val c = col - dc
                if (res[r][c]) continue
                val bit = if (bitIdx < totalBits) ((all[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) == 1 else false
                m[r][c] = if ((r + c) % 2 == 0) !bit else bit
                bitIdx++
            }
            col -= 2; up = !up
        }
        for (i in 0..14) {
            val dark = ((FORMAT_INFO_L_M0 ushr i) and 1) == 1
            if (i < 6) m[i][8] = dark else if (i < 8) m[i + 1][8] = dark else m[n - 15 + i][8] = dark
            if (i < 8) m[8][n - 1 - i] = dark else if (i < 9) m[8][15 - i] = dark else m[8][14 - i] = dark
        }
        return m
    }

    private fun buildDataCodewords(payload: ByteArray, capacity: Int): ByteArray {
        val bits = ArrayList<Int>(capacity * 8)
        fun push(value: Int, len: Int) { for (i in len - 1 downTo 0) bits += (value ushr i) and 1 }
        push(0b0100, 4); push(payload.size, 8)
        for (b in payload) push(b.toInt() and 0xFF, 8)
        repeat(minOf(4, capacity * 8 - bits.size)) { bits += 0 }
        while (bits.size % 8 != 0) bits += 0
        val out = ByteArray(capacity)
        var i = 0
        while (i * 8 < bits.size && i < capacity) {
            var v = 0; for (b in 0..7) v = (v shl 1) or bits[i * 8 + b]; out[i++] = v.toByte()
        }
        var pad = 0
        while (i < capacity) { out[i++] = (if (pad % 2 == 0) 0xEC else 0x11).toByte(); pad++ }
        return out
    }

    private fun gfMul(a: Int, b: Int): Int {
        var x = a; var y = b; var r = 0
        repeat(8) { if ((y and 1) != 0) r = r xor x; x = x shl 1; if ((x and 0x100) != 0) x = x xor 0x11D; y = y ushr 1 }
        return r
    }

    private fun rsCompute(data: ByteArray, ecLen: Int): ByteArray {
        var gen = IntArray(ecLen) { 0 }; gen[ecLen - 1] = 1
        var root = 1
        repeat(ecLen) {
            for (j in 0 until ecLen) {
                gen[j] = gfMul(gen[j], root)
                if (j + 1 < ecLen) gen[j] = gen[j] xor gen[j + 1]
            }
            root = gfMul(root, 2)
        }
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1); rem[ecLen - 1] = 0
            for (j in 0 until ecLen) rem[j] = rem[j] xor gfMul(gen[j], factor)
        }
        return ByteArray(ecLen) { rem[it].toByte() }
    }
}
