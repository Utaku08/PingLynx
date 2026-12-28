package io.pinglynx.feature.sysadmin

import com.example.wiprober.core.dispatchers.FixedDispatcherProvider
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SysadminViewModelsTest {

    private class FakeSshPort : SshPort {
        var nextChallenge: SshHostKeyChallenge? = null
        var disconnected = false
        override suspend fun connect(request: SshConnectionRequest): AppResult<SshHostKeyChallenge?> =
            AppResult.Success(nextChallenge)
        override suspend fun respondHostKey(host: String, port: Int, fingerprintSha256: String, accepted: Boolean): AppResult<Unit> =
            AppResult.Success(Unit)
        override suspend fun sendCommand(command: String): AppResult<List<String>> =
            if (command == "flood") AppResult.Success((1..550).map { "line-$it" })
            else AppResult.Success(listOf("ok:$command"))
        override suspend fun disconnect(): AppResult<Unit> {
            disconnected = true
            return AppResult.Success(Unit)
        }
    }

    private class FakeSnmpPort : SnmpPort {
        override suspend fun get(request: SnmpRequest): AppResult<SnmpVarBind> =
            AppResult.Success(SnmpVarBind(request.oid, value = "PingLynx-AP"))
        override suspend fun walk(request: SnmpRequest): AppResult<List<SnmpVarBind>> =
            AppResult.Success(
                listOf(
                    SnmpVarBind("1.3.6.1.2.1.1.1.0", value = "Linux"),
                    SnmpVarBind("1.3.6.1.2.1.1.5.0", value = "gw-01")
                )
            )
        override fun resolveMib(oid: String): String = when (oid) {
            "1.3.6.1.2.1.1.1.0" -> "sysDescr.0"
            "1.3.6.1.2.1.1.5.0" -> "sysName.0"
            else -> ""
        }
    }

    private class FakeLanTransferPort : LanTransferPort {
        var failed = 0
        var stopped = false
        override suspend fun start(sharedPath: String, port: Int): AppResult<LanTransferInfo> {
            failed = 0; stopped = false
            return AppResult.Success(LanTransferInfo(LanTransferState.RUNNING, "192.168.1.50", port, "123456", sharedPath))
        }
        override suspend fun stop(): AppResult<LanTransferInfo> {
            stopped = true
            return AppResult.Success(LanTransferInfo(LanTransferState.STOPPED))
        }
        override suspend fun rotatePin(): AppResult<LanTransferInfo> =
            AppResult.Success(LanTransferInfo(LanTransferState.RUNNING, "192.168.1.50", 8080, "654321"))
        override suspend fun recordFailedAttempt(): AppResult<LanTransferInfo> {
            failed++
            val state = if (failed >= 3) LanTransferState.LOCKED_OUT else LanTransferState.RUNNING
            return AppResult.Success(LanTransferInfo(state, failedAttempts = failed))
        }
    }

    private class FakeVaultPort : VaultPort {
        var initialized = false
        var locked = true
        private var storedPin = ""
        private val entries = linkedMapOf<String, VaultEntry>()
        private val secrets = mutableMapOf<String, String>()
        override suspend fun isInitialized(): AppResult<Boolean> = AppResult.Success(initialized)
        override suspend fun setupPin(pin: String): AppResult<Unit> {
            initialized = true; locked = false; storedPin = pin
            return AppResult.Success(Unit)
        }
        override suspend fun unlock(pin: String): AppResult<Boolean> {
            val ok = initialized && pin == storedPin
            locked = !ok
            return AppResult.Success(ok)
        }
        override suspend fun lock() { locked = true }
        override suspend fun listEntries(): AppResult<List<VaultEntry>> = AppResult.Success(entries.values.toList())
        override suspend fun upsertEntry(entry: VaultEntry, secret: String?): AppResult<Unit> {
            entries[entry.id] = entry
            if (secret != null) secrets[entry.id] = secret
            return AppResult.Success(Unit)
        }
        override suspend fun deleteEntry(id: String): AppResult<Unit> {
            entries.remove(id); secrets.remove(id)
            return AppResult.Success(Unit)
        }
        override suspend fun revealSecret(id: String): AppResult<String?> = AppResult.Success(secrets[id])
    }

    private class FakeCalcPort : CalculatorPort {
        override fun computeVlsm(cidr: String): AppResult<VlsmResult> =
            if (cidr.contains("/")) AppResult.Success(VlsmResult("192.168.1.0", "192.168.1.255", "192.168.1.1", "192.168.1.254", "255.255.255.0", 254, 24))
            else AppResult.Failure(ErrorCode.INVALID_INPUT, "Invalid CIDR")
        override fun computePoe(standard: String, budgetWatts: Double, loadsWatts: List<Double>): AppResult<PoeResult> {
            val used = loadsWatts.sum()
            return AppResult.Success(PoeResult(standard, budgetWatts, used, budgetWatts - used, (used / budgetWatts) * 100.0, used > budgetWatts))
        }
        override fun computeRf(distanceMeters: Double, frequencyMhz: Double): AppResult<RfCalcResult> =
            AppResult.Success(RfCalcResult(distanceMeters, frequencyMhz, 80.5, 1.2))
    }

    private class FakeWifiQrPort : WifiQrPort {
        override fun encode(payload: WifiQrPayload): AppResult<String> =
            AppResult.Success("WIFI:T:${payload.security.name};S:${payload.ssid};P:${payload.password};;")
        override fun parse(raw: String): AppResult<WifiQrPayload> =
            if (raw.startsWith("WIFI:")) AppResult.Success(WifiQrPayload("Lab", "secret", WifiQrSecurity.WPA))
            else AppResult.Failure(ErrorCode.INVALID_INPUT, "Not a Wi-Fi QR")
        override fun redact(payload: WifiQrPayload): String =
            "WIFI:T:${payload.security.name};S:${payload.ssid};P:••••;;"
    }

    private class FakeRouterGuidePort : RouterGuidePort {
        private val db = listOf(
            RouterBrandEntry("Proximus", "b-box 3V+", "192.168.1.1", "User", "label"),
            RouterBrandEntry("Ubiquiti", "UniFi UCG", "192.168.1.1", "ubnt", "ubnt", "PRO")
        )
        override fun search(query: String): List<RouterBrandEntry> =
            if (query.isBlank()) db else db.filter { it.brand.contains(query, true) || it.model.contains(query, true) }
    }

    private class FakePcapBridgePort(var installed: Boolean = true) : PcapBridgePort {
        var launched = false
        override fun availability(): PcapStatus = PcapStatus(installed, versionName = if (installed) "1.8.0" else null)
        override suspend fun launchCapture(targetFilter: String): AppResult<Unit> {
            launched = true
            return AppResult.Success(Unit)
        }
    }

    private data class Harness(
        val ssh: FakeSshPort = FakeSshPort(),
        val snmp: FakeSnmpPort = FakeSnmpPort(),
        val lan: FakeLanTransferPort = FakeLanTransferPort(),
        val vault: FakeVaultPort = FakeVaultPort(),
        val pcap: FakePcapBridgePort = FakePcapBridgePort(),
        var nowMs: Long = 1_000L
    ) {
        val deps = SysadminDependencies(
            sshPort = ssh,
            snmpPort = snmp,
            lanTransferPort = lan,
            vaultPort = vault,
            calculatorPort = FakeCalcPort(),
            wifiQrPort = FakeWifiQrPort(),
            routerGuidePort = FakeRouterGuidePort(),
            pcapBridgePort = pcap,
            dispatchers = FixedDispatcherProvider(Dispatchers.Unconfined),
            clockMs = { nowMs },
            vaultLockTimeoutSec = 60L,
            sshBufferLimit = 500
        )
    }

    @Test
    fun catalogHasExact24ItemsAcross4SectionsIncludingWol() {
        assertEquals(24, SysadminToolsCatalog.ITEMS.size)
        assertEquals(24, SysadminToolsCatalog.ITEMS.map { it.id }.toSet().size)
        assertEquals(SysadminToolSection.entries.toSet(), SysadminToolsCatalog.ITEMS.map { it.section }.toSet())
        assertTrue(SysadminToolsCatalog.ITEMS.any { it.id == SysadminToolId.WOL })
    }

    @Test
    fun utilitiesHubFiltersByQueryAndSection() {
        val vm = SysadminUtilitiesViewModel(Harness().deps)
        vm.selectToolSection(SysadminToolSection.SECURITY)
        assertEquals(5, vm.uiState.value.filteredTools.size)
        vm.updateToolQuery("pcap")
        assertEquals(listOf(SysadminToolId.PCAP_CAPTURE), vm.uiState.value.filteredTools.map { it.id })
    }

    @Test
    fun sshConnectHostKeyChallengeBufferCapAndDisconnect() {
        val h = Harness()
        h.ssh.nextChallenge = SshHostKeyChallenge("10.0.0.1", 22, "SHA256:abc", isMismatch = false)
        val vm = SysadminSessionViewModel(h.deps)
        vm.connectSsh(SshConnectionRequest("10.0.0.1", 22, "admin", "top-secret"))
        assertEquals(SshSessionState.AWAITING_HOST_KEY, vm.uiState.value.sshState)
        assertFalse(vm.uiState.value.toString().contains("top-secret"))
        vm.respondSshHostKey(accepted = true)
        assertEquals(SshSessionState.CONNECTED, vm.uiState.value.sshState)
        vm.sendSshCommand("flood")
        assertEquals(500, vm.uiState.value.sshBuffer.size)
        vm.disconnectSsh(clearBuffer = true)
        assertEquals(SshSessionState.DISCONNECTED, vm.uiState.value.sshState)
        assertTrue(vm.uiState.value.sshBuffer.isEmpty())
    }

    @Test
    fun sshHostKeyMismatchIsRejected() {
        val h = Harness()
        h.ssh.nextChallenge = SshHostKeyChallenge("10.0.0.2", 22, "SHA256:bad", isMismatch = true)
        val vm = SysadminSessionViewModel(h.deps)
        vm.connectSsh(SshConnectionRequest("10.0.0.2", 22, "root", "pw"))
        vm.respondSshHostKey(accepted = true)
        assertEquals(SshSessionState.DISCONNECTED, vm.uiState.value.sshState)
        assertNotNull(vm.uiState.value.sshError)
    }

    @Test
    fun snmpGetWalkAndMibResolution() {
        val vm = SysadminSessionViewModel(Harness().deps)
        vm.snmpGet(SnmpRequest("10.0.0.1", oid = "1.3.6.1.2.1.1.5.0"))
        assertEquals("sysName.0", vm.uiState.value.snmpResults.single().symbol)
        vm.snmpWalk(SnmpRequest("10.0.0.1", oid = "1.3.6.1.2.1.1"))
        assertEquals(listOf("sysDescr.0", "sysName.0"), vm.uiState.value.snmpResults.map { it.symbol })
    }

    @Test
    fun lanTransferStartRotateLockoutAndStop() {
        val vm = SysadminSessionViewModel(Harness().deps)
        vm.startLanTransfer("/exports")
        assertEquals(LanTransferState.RUNNING, vm.uiState.value.lanTransfer.state)
        vm.rotateLanPin()
        assertEquals("654321", vm.uiState.value.lanTransfer.pin)
        repeat(3) { vm.onLanPinFailedAttempt() }
        assertEquals(LanTransferState.LOCKED_OUT, vm.uiState.value.lanTransfer.state)
        vm.stopLanTransfer()
        assertEquals(LanTransferState.STOPPED, vm.uiState.value.lanTransfer.state)
    }

    @Test
    fun vaultSetupUnlockRevealAutoLockAndPurge() {
        val h = Harness()
        val vm = SysadminSessionViewModel(h.deps)
        vm.setupVault("123456")
        assertEquals(VaultState.UNLOCKED, vm.uiState.value.vaultState)
        vm.saveVaultEntry(VaultEntry("e1", "CorpWiFi"), "s3cr3t")
        vm.revealVaultSecret("e1")
        assertEquals("s3cr3t", vm.uiState.value.revealedSecret)
        h.nowMs += 61_000L
        assertTrue(vm.checkVaultAutoLock())
        assertEquals(VaultState.LOCKED, vm.uiState.value.vaultState)
        assertTrue(vm.uiState.value.vaultEntries.isEmpty())
        assertNull(vm.uiState.value.revealedSecret)
    }

    @Test
    fun calculatorsVlsmPoeRfUpdateState() {
        val vm = SysadminUtilitiesViewModel(Harness().deps)
        vm.calculateVlsm("192.168.1.0/24")
        assertEquals(254L, vm.uiState.value.vlsmResult?.usableHosts)
        vm.calculatePoe("802.3at", 60.0, listOf(20.0, 25.0))
        assertFalse(vm.uiState.value.poeResult?.overloaded ?: true)
        vm.calculateRf(50.0, 5180.0)
        assertEquals(80.5, vm.uiState.value.rfResult?.fsplDb ?: 0.0, 0.001)
    }

    @Test
    fun wifiQrEncodeMatrixParseAndRedaction() {
        val vm = SysadminUtilitiesViewModel(Harness().deps)
        vm.encodeWifiQr(WifiQrPayload("Office", "p@ssword"))
        assertTrue(vm.uiState.value.qrMatrix.size >= 21)
        assertEquals(vm.uiState.value.qrMatrix.size, vm.uiState.value.qrMatrix.first().size)
        assertTrue(vm.uiState.value.qrRedactedPreview?.contains("••••") == true)
        vm.parseWifiQr("WIFI:T:WPA;S:Lab;P:secret;;")
        assertEquals("Lab", vm.uiState.value.qrPayload?.ssid)
    }

    @Test
    fun routerGuideSearchAndPcapBridge() {
        val h = Harness()
        val vm = SysadminUtilitiesViewModel(h.deps)
        vm.searchRouters("uni")
        assertEquals(1, vm.uiState.value.routerEntries.size)
        vm.launchPcapCapture("tcp")
        assertTrue(vm.uiState.value.pcapLaunched)
        assertTrue(h.pcap.launched)
    }

    @Test
    fun stopAllDisconnectsStopsLanAndPurgesVault() {
        val h = Harness()
        val vm = SysadminSessionViewModel(h.deps)
        vm.setupVault("0000")
        vm.saveVaultEntry(VaultEntry("e1", "Home"), "pw")
        vm.startLanTransfer("/tmp")
        vm.stopAll()
        assertTrue(h.ssh.disconnected)
        assertTrue(h.lan.stopped)
        assertTrue(h.vault.locked)
        assertTrue(vm.uiState.value.vaultEntries.isEmpty())
        assertNull(vm.uiState.value.revealedSecret)
    }
}
