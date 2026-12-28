package com.example.wiprober.ui.sysadmin

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeIntentLauncher
import com.example.wiprober.engine.integrations.*
import com.example.wiprober.engine.tools.*
import com.example.wiprober.engine.tools.SnmpVersion as EngineSnmpVersion
import com.example.wiprober.engine.tools.SshAuthMode as EngineSshAuthMode
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import io.pinglynx.feature.sysadmin.*
import io.pinglynx.feature.sysadmin.SnmpVarBind
import io.pinglynx.feature.sysadmin.SnmpVersion
import io.pinglynx.feature.sysadmin.SshAuthMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext

/**
 * Thin `:app` adapter bridging M2/M5 engines to `:features:feature-sysadmin-tools`.
 * Zero engines or `AppDatabase` instances are constructed inside `@Composable`.
 */
object SysadminAppAdapters {

    fun createDependencies(
        context: Context,
        settingsProvider: () -> MapperSettings = { MapperSettings() }
    ): SysadminDependencies {
        val app = context.applicationContext
        val knownHosts = SharedPreferencesKnownHostStore(app)
        val sshEngine = SshTelnetEngine(knownHosts, DefaultDispatcherProvider)
        val snmpEngine = SnmpMibEngine(dispatchers = DefaultDispatcherProvider)
        val transferEngine = WifiFileTransferEngine(DefaultDispatcherProvider)
        val vault = WifiPasswordVault(
            backend = AndroidKeystoreVaultBackend(app),
            autoLockMs = settingsProvider().vaultLockTimeoutSec.coerceAtLeast(30).toLong() * 1_000L
        )
        val pcapBridge = PcapDroidBridge(DefaultDispatcherProvider)
        val activeSsh = AtomicReference<TerminalSessionHandle?>(null)
        val transferFails = AtomicInteger(0)

        val sshPort = object : SshPort {
            override suspend fun connect(request: SshConnectionRequest): AppResult<SshHostKeyChallenge?> =
                runSafe(ErrorCode.IO_FAILURE) {
                    activeSsh.getAndSet(null)?.close()
                    var challenge: SshHostKeyChallenge? = null
                    val req = SshConnectRequest(
                        protocol = if (request.port == 23) TerminalProtocol.TELNET else TerminalProtocol.SSH,
                        host = request.host.trim(),
                        port = request.port,
                        username = request.username.trim(),
                        authMode = if (request.authMode == SshAuthMode.PASSWORD) EngineSshAuthMode.PASSWORD else EngineSshAuthMode.PRIVATE_KEY,
                        secret = if (request.authMode == SshAuthMode.PASSWORD) SshProfileSecret(password = request.secret) else SshProfileSecret(privateKeyPem = request.secret)
                    )
                    val handle = sshEngine.connect(req) { ch ->
                        if (request.acceptUnknownKey || ch.status == HostKeyStatus.MATCHED) HostKeyDecision.ACCEPT_ONCE
                        else {
                            challenge = SshHostKeyChallenge(ch.host, ch.port, ch.sha256Fingerprint, ch.status == HostKeyStatus.CHANGED_MISMATCH)
                            HostKeyDecision.REJECT
                        }
                    }
                    activeSsh.set(handle)
                    challenge
                }

            override suspend fun respondHostKey(host: String, port: Int, fingerprintSha256: String, accepted: Boolean): AppResult<Unit> =
                runSafe(ErrorCode.IO_FAILURE) {
                    if (accepted) knownHosts.saveFingerprint(host, port, fingerprintSha256)
                    else activeSsh.getAndSet(null)?.close()
                }

            override suspend fun sendCommand(command: String): AppResult<List<String>> {
                val handle = activeSsh.get() ?: return AppResult.Failure(ErrorCode.STATE_CONFLICT, "Aucune session SSH active")
                return runSafe(ErrorCode.IO_FAILURE) { handle.sendCommand(command); listOf("> $command") }
            }

            override suspend fun disconnect(): AppResult<Unit> = runSafe(ErrorCode.IO_FAILURE) {
                activeSsh.getAndSet(null)?.close()
            }
        }

        val snmpPort = object : SnmpPort {
            override suspend fun get(request: SnmpRequest): AppResult<SnmpVarBind> = runSafe(ErrorCode.IO_FAILURE) {
                val res = snmpEngine.get(request.toEngineTarget(), listOf(request.oid))
                if (res.errorMessage != null) throw IllegalStateException(res.errorMessage)
                val vb = res.varBinds.firstOrNull() ?: throw IllegalStateException("Réponse SNMP vide")
                SnmpVarBind(vb.oid, vb.name.ifBlank { SnmpMibDictionary.resolveName(vb.oid) }, vb.displayValue, vb.valueType.name)
            }

            override suspend fun walk(request: SnmpRequest): AppResult<List<SnmpVarBind>> = runSafe(ErrorCode.IO_FAILURE) {
                snmpEngine.walk(request.toEngineTarget(), request.oid).toList().map { vb ->
                    SnmpVarBind(vb.oid, vb.name.ifBlank { SnmpMibDictionary.resolveName(vb.oid) }, vb.displayValue, vb.valueType.name)
                }
            }

            override fun resolveMib(oid: String): String = SnmpMibDictionary.resolveName(oid)
        }

        val lanTransferPort = object : LanTransferPort {
            override suspend fun start(sharedPath: String, port: Int): AppResult<LanTransferInfo> =
                withContext(DefaultDispatcherProvider.io) {
                    val dir = sharedPath.trim().takeIf { it.isNotEmpty() }?.let(::File) ?: File(app.filesDir, "lan_transfer")
                    val ip = WifiLanAddressResolver.resolveActiveWifiIpv4(app)
                        ?: return@withContext AppResult.Failure(ErrorCode.OS_TOGGLE_OFF, "Connectez-vous à un réseau Wi-Fi privé (RFC1918)")
                    transferEngine.start(dir, ip, port).fold(
                        onSuccess = { s ->
                            transferFails.set(0)
                            AppResult.Success(LanTransferInfo(LanTransferState.RUNNING, s.boundIp.orEmpty(), s.port, s.pin, dir.absolutePath, s.activeClients, 0))
                        },
                        onFailure = { AppResult.Failure(ErrorCode.IO_FAILURE, it.message ?: "Échec serveur LAN") }
                    )
                }

            override suspend fun stop(): AppResult<LanTransferInfo> = runSafe(ErrorCode.IO_FAILURE) {
                transferEngine.stop(); transferFails.set(0); LanTransferInfo(state = LanTransferState.STOPPED)
            }

            override suspend fun rotatePin(): AppResult<LanTransferInfo> = runSafe(ErrorCode.IO_FAILURE) {
                val pin = transferEngine.rotatePin()
                val s = transferEngine.state.value
                LanTransferInfo(if (s.running) LanTransferState.RUNNING else LanTransferState.STOPPED, s.boundIp.orEmpty(), s.port, pin, "", s.activeClients, transferFails.get())
            }

            override suspend fun recordFailedAttempt(): AppResult<LanTransferInfo> = runSafe(ErrorCode.IO_FAILURE) {
                val fails = transferFails.incrementAndGet()
                val s = transferEngine.state.value
                val st = if (fails >= 5) LanTransferState.LOCKED_OUT else if (s.running) LanTransferState.RUNNING else LanTransferState.STOPPED
                LanTransferInfo(st, s.boundIp.orEmpty(), s.port, s.pin, "", s.activeClients, fails)
            }
        }

        val vaultPort = object : VaultPort {
            override suspend fun isInitialized(): AppResult<Boolean> = runSafe(ErrorCode.IO_FAILURE) { vault.isPinConfigured() }
            override suspend fun setupPin(pin: String): AppResult<Unit> = runSafe(ErrorCode.INVALID_INPUT) {
                if (!vault.configurePin(pin)) throw IllegalArgumentException("PIN invalide (4–12 chiffres)")
                vault.unlock(pin)
            }
            override suspend fun unlock(pin: String): AppResult<Boolean> = runSafe(ErrorCode.SECURITY_EXCEPTION) { vault.unlock(pin) }
            override suspend fun lock() { vault.lock() }
            override suspend fun listEntries(): AppResult<List<VaultEntry>> = runSafe(ErrorCode.SECURITY_EXCEPTION) {
                vault.listEntries().orEmpty().map { VaultEntry(it.id, it.ssid, it.bssid, it.security, it.locationNote, it.updatedAtMs) }
            }
            override suspend fun upsertEntry(entry: VaultEntry, secret: String?): AppResult<Unit> = runSafe(ErrorCode.SECURITY_EXCEPTION) {
                val existing = vault.listEntries()?.firstOrNull { it.id == entry.id }
                val pw = secret?.takeIf { it.isNotEmpty() } ?: existing?.password.orEmpty()
                if (!vault.upsertEntry(VaultWifiEntry(entry.id, entry.ssid, entry.security, pw, entry.bssid, entry.notes, entry.updatedAtMs))) {
                    throw IllegalStateException("Coffre verrouillé")
                }
            }
            override suspend fun deleteEntry(id: String): AppResult<Unit> = runSafe(ErrorCode.SECURITY_EXCEPTION) {
                if (!vault.deleteEntry(id)) throw IllegalStateException("Entrée introuvable ou coffre verrouillé")
            }
            override suspend fun revealSecret(id: String): AppResult<String?> = runSafe(ErrorCode.SECURITY_EXCEPTION) {
                vault.listEntries()?.firstOrNull { it.id == id }?.password
            }
        }

        val calculatorPort = object : CalculatorPort {
            override fun computeVlsm(cidr: String): AppResult<VlsmResult> =
                VlsmCalculator.allocateIpv4(cidr.trim(), listOf(Ipv4SubnetRequest("LAN", 2))).fold(
                    onSuccess = { r ->
                        val a = r.allocations.first()
                        AppResult.Success(VlsmResult(a.network, a.broadcast, a.firstHost, a.lastHost, a.subnetMask, a.usableHosts, a.prefix))
                    },
                    onFailure = { AppResult.Failure(ErrorCode.INVALID_INPUT, it.message ?: "CIDR invalide") }
                )

            override fun computePoe(standard: String, budgetWatts: Double, loadsWatts: List<Double>): AppResult<PoeResult> =
                runSafe(ErrorCode.INVALID_INPUT) {
                    val used = loadsWatts.filter { it.isFinite() && it >= 0.0 }.sum()
                    val pct = if (budgetWatts > 0.0) (used / budgetWatts) * 100.0 else 0.0
                    PoeResult(standard, budgetWatts, used, budgetWatts - used, pct, used > budgetWatts)
                }

            override fun computeRf(distanceMeters: Double, frequencyMhz: Double): AppResult<RfCalcResult> =
                runSafe(ErrorCode.INVALID_INPUT) {
                    RfCalcResult(
                        distanceMeters, frequencyMhz,
                        RfLinkBudgetCalculator.fsplDb(distanceMeters, frequencyMhz),
                        RfLinkBudgetCalculator.fresnelZone1MidpointMeters(distanceMeters, frequencyMhz)
                    )
                }
        }

        val wifiQrPort = object : WifiQrPort {
            override fun encode(payload: WifiQrPayload): AppResult<String> = runSafe(ErrorCode.INVALID_INPUT) {
                val auth = when (payload.security) {
                    WifiQrSecurity.WPA -> WifiQrAuthType.WPA
                    WifiQrSecurity.WEP -> WifiQrAuthType.WEP
                    WifiQrSecurity.NOPASS -> WifiQrAuthType.NOPASS
                }
                WifiQrCodec.encode(WifiQrConfig(payload.ssid, auth, payload.password, payload.hidden))
            }

            override fun parse(raw: String): AppResult<WifiQrPayload> = runSafe(ErrorCode.INVALID_INPUT) {
                val cfg = WifiQrCodec.parse(raw) ?: throw IllegalArgumentException("Payload WIFI: invalide")
                val sec = when (cfg.authType) {
                    WifiQrAuthType.WPA, WifiQrAuthType.SAE -> WifiQrSecurity.WPA
                    WifiQrAuthType.WEP -> WifiQrSecurity.WEP
                    WifiQrAuthType.NOPASS -> WifiQrSecurity.NOPASS
                }
                WifiQrPayload(cfg.ssid, cfg.password, sec, cfg.hidden)
            }

            override fun redact(payload: WifiQrPayload): String =
                "WIFI:T:${payload.security.name};S:${payload.ssid};P:${if (payload.password.isEmpty()) "" else "***"};;"
        }

        val routerGuidePort = object : RouterGuidePort {
            override fun search(query: String): List<RouterBrandEntry> =
                RouterDefaultGuideRepository.search(query).map { e ->
                    RouterBrandEntry(e.brand, e.modelOrSeries, e.defaultIp, e.username, e.passwordHint, e.regionTag, e.resetTip)
                }
        }

        val pcapBridgePort = object : PcapBridgePort {
            override fun availability(): PcapStatus = when (val av = pcapBridge.checkAvailability(app)) {
                is PcapDroidAvailability.Installed -> PcapStatus(true, PcapDroidBridge.PCAPDROID_PACKAGE, av.versionName)
                is PcapDroidAvailability.NotInstalled -> PcapStatus(false, av.packageName, null)
            }

            override suspend fun launchCapture(targetFilter: String): AppResult<Unit> {
                val safUri = settingsProvider().safTreeUri?.takeIf { it.isNotBlank() }?.let(Uri::parse)
                val cfg = PcapCaptureConfig("pinglynx_capture.pcap", targetFilter.trim().takeIf { it.isNotEmpty() }, safUri)
                return when (val res = pcapBridge.prepareStartCaptureIntent(app, cfg)) {
                    is PcapIntentResult.Ready -> SafeIntentLauncher.startActivity(app, res.intent, tag = "PcapBridge")
                    is PcapIntentResult.AppNotInstalled -> AppResult.Failure(ErrorCode.ACTIVITY_NOT_FOUND, res.message)
                    is PcapIntentResult.InvalidConfig -> AppResult.Failure(ErrorCode.INVALID_INPUT, res.reason)
                }
            }
        }

        return SysadminDependencies(
            sshPort, snmpPort, lanTransferPort, vaultPort, calculatorPort, wifiQrPort, routerGuidePort, pcapBridgePort,
            DefaultDispatcherProvider, vaultLockTimeoutSec = settingsProvider().vaultLockTimeoutSec.coerceAtLeast(30).toLong()
        )
    }

    /** Routes degraded-state remediation safely without bare `startActivity`. */
    fun handleRemediation(context: Context, action: RemediationAction, onRequestPermissions: ((Array<String>) -> Unit)? = null) {
        if (action is RemediationAction.RequestPermissions && onRequestPermissions != null) onRequestPermissions(action.permissions.toTypedArray())
        else SafeIntentLauncher.launchRemediation(context, action)
    }

    /** Opens PCAPdroid F-Droid page via [SafeIntentLauncher]. */
    fun openPcapDroidInstall(context: Context): AppResult<Unit> =
        SafeIntentLauncher.startActivityForAction(context, Intent.ACTION_VIEW, Uri.parse(PcapDroidBridge.FDROID_URL), tag = "PcapInstall")

    /** CameraX preview slot hosted in `:app` for `WifiQrRoute`. */
    @Composable
    fun QrCameraPreview(modifier: Modifier = Modifier) {
        val ctx = LocalContext.current
        val owner = LocalLifecycleOwner.current
        val hasCam = remember(ctx) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        }
        if (!hasCam) {
            Box(
                modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh).border(1.dp, PingLynxThemeTokens.colors.hudBorder, RoundedCornerShape(8.dp)),
                Alignment.Center
            ) {
                Text("Permission caméra requise pour l'aperçu CameraX.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return
        }
        val view = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
        DisposableEffect(owner) {
            val future = ProcessCameraProvider.getInstance(ctx)
            var provider: ProcessCameraProvider? = null
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
            future.addListener({
                runCatching {
                    provider = future.get()
                    provider?.unbind(preview)
                    provider?.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview)
                }
            }, ContextCompat.getMainExecutor(ctx))
            onDispose { runCatching { provider?.unbind(preview) } }
        }
        Box(modifier) {
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
            Box(Modifier.size(120.dp).align(Alignment.Center).border(2.dp, Color(0xFF00E5FF), RoundedCornerShape(8.dp)))
        }
    }

    private fun SnmpRequest.toEngineTarget(): SnmpTarget = SnmpTarget(
        host = host.trim(),
        port = port,
        version = when (version) {
            SnmpVersion.V1 -> EngineSnmpVersion.V1
            SnmpVersion.V2C -> EngineSnmpVersion.V2C
            SnmpVersion.V3 -> EngineSnmpVersion.V3
        },
        community = community,
        v3Username = v3User,
        timeoutMs = timeoutMs.coerceIn(200L, 5_000L).toInt()
    )
}
