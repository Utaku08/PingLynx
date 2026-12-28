package io.pinglynx.feature.sysadmin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.system.SafeCoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking

/**
 * Manages stateful sysadmin sessions: SSH (SHA-256 host-key pin + bounded buffer, zero persisted password),
 * SNMP GET/WALK + MIB resolution, LAN HTTP transfer (PIN & lockout), and Keystore-backed Wi-Fi Vault.
 */
class SysadminSessionViewModel(private val deps: SysadminDependencies) : ViewModel() {

    private val scope = SafeCoroutineScope(
        tag = "SysadminSessionVM",
        dispatcher = deps.dispatchers.mainImmediate,
        onError = { err ->
            _uiState.update {
                it.copy(engineState = EngineState.Degraded(DegradeCode.INTERNAL_ERROR, err.message ?: "Unexpected session error"), message = err.message)
            }
        }
    )

    private val _uiState = MutableStateFlow(SysadminSessionUiState())
    val uiState: StateFlow<SysadminSessionUiState> = _uiState.asStateFlow()

    private val maxBufferLines: Int = deps.sshBufferLimit.coerceIn(1, MAX_SSH_BUFFER_LIMIT)
    private var nextLineId: Long = 1L

    fun connectSsh(request: SshConnectionRequest) {
        if (request.host.isBlank() || request.username.isBlank()) {
            _uiState.update { it.copy(sshState = SshSessionState.ERROR, sshError = "Host and username are required") }
            return
        }
        _uiState.update {
            it.copy(
                engineState = EngineState.Starting,
                sshState = SshSessionState.CONNECTING,
                sshHost = request.host.trim(),
                sshPort = request.port,
                sshUsername = request.username.trim(),
                sshChallenge = null,
                sshError = null
            )
        }
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.sshPort.connect(request)) {
                is AppResult.Success -> _uiState.update {
                    val ch = res.value
                    it.copy(
                        engineState = EngineState.Running,
                        sshState = if (ch != null) SshSessionState.AWAITING_HOST_KEY else SshSessionState.CONNECTED,
                        sshChallenge = ch
                    )
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(engineState = EngineState.Degraded(DegradeCode.IO_ERROR, res.message), sshState = SshSessionState.ERROR, sshError = res.message)
                }
            }
        }
    }

    fun respondSshHostKey(accepted: Boolean) {
        val ch = _uiState.value.sshChallenge ?: return
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.sshPort.respondHostKey(ch.host, ch.port, ch.fingerprintSha256, accepted)) {
                is AppResult.Success -> _uiState.update {
                    if (accepted && !ch.isMismatch) it.copy(sshState = SshSessionState.CONNECTED, sshChallenge = null, sshError = null)
                    else it.copy(sshState = SshSessionState.DISCONNECTED, sshChallenge = null, sshError = if (ch.isMismatch) "Host key mismatch rejected" else "Host key rejected")
                }
                is AppResult.Failure -> _uiState.update { it.copy(sshState = SshSessionState.ERROR, sshChallenge = null, sshError = res.message) }
            }
        }
    }

    fun sendSshCommand(command: String) {
        if (command.isBlank()) return
        if (_uiState.value.sshState != SshSessionState.CONNECTED) {
            _uiState.update { it.copy(sshError = "SSH session is not connected") }
            return
        }
        appendSshLines(listOf("$ $command"), isError = false)
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.sshPort.sendCommand(command)) {
                is AppResult.Success -> appendSshLines(res.value, isError = false)
                is AppResult.Failure -> {
                    appendSshLines(listOf(res.message), isError = true)
                    _uiState.update { it.copy(sshError = res.message) }
                }
            }
        }
    }

    fun disconnectSsh(clearBuffer: Boolean = false) {
        scope.launchSafe(deps.dispatchers.io) {
            deps.sshPort.disconnect()
            _uiState.update {
                it.copy(sshState = SshSessionState.DISCONNECTED, sshChallenge = null, sshBuffer = if (clearBuffer) emptyList() else it.sshBuffer, sshError = null)
            }
        }
    }

    fun snmpGet(request: SnmpRequest) {
        _uiState.update { it.copy(snmpLoading = true, snmpError = null) }
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.snmpPort.get(request)) {
                is AppResult.Success -> _uiState.update { it.copy(snmpLoading = false, snmpResults = listOf(enrichMib(res.value)), snmpError = null) }
                is AppResult.Failure -> _uiState.update { it.copy(snmpLoading = false, snmpError = res.message) }
            }
        }
    }

    fun snmpWalk(request: SnmpRequest) {
        _uiState.update { it.copy(snmpLoading = true, snmpError = null) }
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.snmpPort.walk(request)) {
                is AppResult.Success -> _uiState.update { it.copy(snmpLoading = false, snmpResults = res.value.map(::enrichMib), snmpError = null) }
                is AppResult.Failure -> _uiState.update { it.copy(snmpLoading = false, snmpError = res.message) }
            }
        }
    }

    fun startLanTransfer(sharedPath: String, port: Int = 8080) {
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.lanTransferPort.start(sharedPath, port)) {
                is AppResult.Success -> _uiState.update { it.copy(lanTransfer = res.value, engineState = EngineState.Running) }
                is AppResult.Failure -> _uiState.update { it.copy(lanTransfer = it.lanTransfer.copy(state = LanTransferState.ERROR, errorMessage = res.message)) }
            }
        }
    }

    fun stopLanTransfer() {
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.lanTransferPort.stop()) {
                is AppResult.Success -> _uiState.update { it.copy(lanTransfer = res.value) }
                is AppResult.Failure -> _uiState.update { it.copy(lanTransfer = it.lanTransfer.copy(state = LanTransferState.ERROR, errorMessage = res.message)) }
            }
        }
    }

    fun rotateLanPin() {
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.lanTransferPort.rotatePin()) {
                is AppResult.Success -> _uiState.update { it.copy(lanTransfer = res.value) }
                is AppResult.Failure -> _uiState.update { it.copy(message = res.message) }
            }
        }
    }

    fun onLanPinFailedAttempt() {
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.lanTransferPort.recordFailedAttempt()) {
                is AppResult.Success -> _uiState.update { it.copy(lanTransfer = res.value) }
                is AppResult.Failure -> _uiState.update { it.copy(message = res.message) }
            }
        }
    }

    fun refreshVaultStatus() {
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.vaultPort.isInitialized()) {
                is AppResult.Success -> _uiState.update { it.copy(vaultState = if (res.value) VaultState.LOCKED else VaultState.UNINITIALIZED, vaultError = null) }
                is AppResult.Failure -> _uiState.update { it.copy(vaultError = res.message) }
            }
        }
    }

    fun setupVault(pin: String) {
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.vaultPort.setupPin(pin)) {
                is AppResult.Success -> {
                    _uiState.update { it.copy(vaultState = VaultState.UNLOCKED, lastVaultActivityMs = deps.clockMs(), vaultError = null) }
                    loadVaultEntries()
                }
                is AppResult.Failure -> _uiState.update { it.copy(vaultError = res.message) }
            }
        }
    }

    fun unlockVault(pin: String) {
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.vaultPort.unlock(pin)) {
                is AppResult.Success -> if (res.value) {
                    _uiState.update { it.copy(vaultState = VaultState.UNLOCKED, lastVaultActivityMs = deps.clockMs(), vaultError = null) }
                    loadVaultEntries()
                } else {
                    _uiState.update { it.copy(vaultState = VaultState.LOCKED, vaultError = "Invalid PIN") }
                }
                is AppResult.Failure -> _uiState.update { it.copy(vaultError = res.message) }
            }
        }
    }

    fun lockVault() {
        scope.launchSafe(deps.dispatchers.io) { deps.vaultPort.lock() }
        purgeVaultUiState()
    }

    fun saveVaultEntry(entry: VaultEntry, secret: String?) {
        if (!touchVaultIfActive()) return
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.vaultPort.upsertEntry(entry, secret)) {
                is AppResult.Success -> loadVaultEntries()
                is AppResult.Failure -> _uiState.update { it.copy(vaultError = res.message) }
            }
        }
    }

    fun deleteVaultEntry(id: String) {
        if (!touchVaultIfActive()) return
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.vaultPort.deleteEntry(id)) {
                is AppResult.Success -> { _uiState.update { it.copy(revealedSecret = null) }; loadVaultEntries() }
                is AppResult.Failure -> _uiState.update { it.copy(vaultError = res.message) }
            }
        }
    }

    fun revealVaultSecret(id: String) {
        if (!touchVaultIfActive()) return
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.vaultPort.revealSecret(id)) {
                is AppResult.Success -> _uiState.update { it.copy(revealedSecret = res.value, lastVaultActivityMs = deps.clockMs()) }
                is AppResult.Failure -> _uiState.update { it.copy(vaultError = res.message) }
            }
        }
    }

    fun checkVaultAutoLock(nowMs: Long = deps.clockMs()): Boolean {
        val state = _uiState.value
        if (state.vaultState != VaultState.UNLOCKED) return false
        val timeoutMs = deps.vaultLockTimeoutSec.coerceAtLeast(1L) * 1_000L
        return if (nowMs - state.lastVaultActivityMs >= timeoutMs) { lockVault(); true } else false
    }

    fun stopAll() {
        runBlocking(deps.dispatchers.io) {
            runCatching { deps.sshPort.disconnect() }
            runCatching { deps.lanTransferPort.stop() }
            runCatching { deps.vaultPort.lock() }
        }
        purgeVaultUiState()
        _uiState.update {
            it.copy(
                sshState = SshSessionState.DISCONNECTED,
                sshChallenge = null,
                lanTransfer = it.lanTransfer.copy(state = LanTransferState.STOPPED),
                engineState = EngineState.Stopped
            )
        }
    }

    override fun onCleared() {
        stopAll()
        scope.close()
        super.onCleared()
    }

    private suspend fun loadVaultEntries() {
        when (val entries = deps.vaultPort.listEntries()) {
            is AppResult.Success -> _uiState.update { it.copy(vaultEntries = entries.value, vaultError = null) }
            is AppResult.Failure -> _uiState.update { it.copy(vaultError = entries.message) }
        }
    }

    private fun touchVaultIfActive(): Boolean {
        if (_uiState.value.vaultState != VaultState.UNLOCKED) {
            _uiState.update { it.copy(vaultError = "Vault is locked") }
            return false
        }
        if (checkVaultAutoLock()) return false
        _uiState.update { it.copy(lastVaultActivityMs = deps.clockMs()) }
        return true
    }

    private fun purgeVaultUiState() {
        _uiState.update {
            val next = if (it.vaultState == VaultState.UNINITIALIZED) VaultState.UNINITIALIZED else VaultState.LOCKED
            it.copy(vaultState = next, vaultEntries = emptyList(), revealedSecret = null, lastVaultActivityMs = 0L)
        }
    }

    private fun enrichMib(vb: SnmpVarBind): SnmpVarBind =
        if (vb.symbol.isNotBlank()) vb else vb.copy(symbol = deps.snmpPort.resolveMib(vb.oid))

    private fun appendSshLines(lines: List<String>, isError: Boolean) {
        if (lines.isEmpty()) return
        val now = deps.clockMs()
        _uiState.update { state ->
            val added = lines.map { SshTerminalLine(id = nextLineId++, text = it, isError = isError, timestampMs = now) }
            val merged = state.sshBuffer + added
            state.copy(sshBuffer = if (merged.size > maxBufferLines) merged.takeLast(maxBufferLines) else merged)
        }
    }

    companion object {
        const val MAX_SSH_BUFFER_LIMIT: Int = 500

        fun factory(deps: SysadminDependencies): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(SysadminSessionViewModel::class.java)) return SysadminSessionViewModel(deps) as T
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
    }
}
