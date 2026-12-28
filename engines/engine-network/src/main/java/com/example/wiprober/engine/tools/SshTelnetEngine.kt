package com.example.wiprober.engine.tools

import android.util.Base64
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.system.SafeCoroutineScope
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Compatibility alias preserving `:app` references to `SshTelnetClientEngine`. */
typealias SshTelnetClientEngine = SshTelnetEngine

/** Live handle for an async SSH or raw TCP Telnet session. */
class TerminalSessionHandle internal constructor(
    private val outputFlow: MutableSharedFlow<String>,
    private val stateFlow: MutableStateFlow<TerminalSessionState>,
    private val errorFlow: MutableStateFlow<String?>,
    private val writer: suspend (ByteArray) -> Unit,
    private val ptyResizer: (Int, Int) -> Unit,
    private val closer: () -> Unit
) {
    val output: Flow<String> = outputFlow.asSharedFlow()
    val state: StateFlow<TerminalSessionState> = stateFlow.asStateFlow()
    val lastError: StateFlow<String?> = errorFlow.asStateFlow()

    suspend fun sendCommand(line: String) {
        val payload = if (line.endsWith("\n") || line.endsWith("\r")) line else "$line\r\n"
        writer(payload.toByteArray(StandardCharsets.UTF_8))
    }

    suspend fun sendRaw(bytes: ByteArray) = writer(bytes)
    fun resizePty(cols: Int, rows: Int) = ptyResizer(cols.coerceIn(20, 400), rows.coerceIn(5, 200))
    fun close() = closer()
}

/** Lightweight async SSH (JSch BSD) and raw TCP Telnet client engine inside [SafeCoroutineScope]. */
class SshTelnetEngine(
    private val knownHostStore: KnownHostStore,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    fun connect(
        request: SshConnectRequest,
        hostKeyVerifier: HostKeyVerifier = HostKeyVerifier { ch ->
            if (ch.status == HostKeyStatus.MATCHED) HostKeyDecision.ACCEPT_ONCE else HostKeyDecision.REJECT
        }
    ): TerminalSessionHandle {
        val validationError = SshHostValidator.validate(request.host, request.port, request.username)
        val out = MutableSharedFlow<String>(extraBufferCapacity = 128)
        val state = MutableStateFlow(if (validationError == null) TerminalSessionState.CONNECTING else TerminalSessionState.ERROR)
        val error = MutableStateFlow(validationError)
        val closed = AtomicBoolean(false)
        val scope = SafeCoroutineScope("SshTelnetEngine", dispatchers.io)
        val sshSession = AtomicReference<Session?>(null)
        val sshChannel = AtomicReference<ChannelShell?>(null)
        val telnetSocket = AtomicReference<Socket?>(null)
        val activeOut = AtomicReference<OutputStream?>(null)
        val readJob = AtomicReference<Job?>(null)

        val closeAll = {
            if (closed.compareAndSet(false, true)) {
                readJob.get()?.cancel()
                runCatching { sshChannel.get()?.disconnect() }
                runCatching { sshSession.get()?.disconnect() }
                runCatching { telnetSocket.get()?.close() }
                activeOut.set(null)
                if (state.value != TerminalSessionState.ERROR) state.value = TerminalSessionState.DISCONNECTED
                scope.close()
            }
        }

        if (validationError != null) return TerminalSessionHandle(out, state, error, {}, { _, _ -> }, closeAll)

        val timeoutMs = request.connectTimeoutMs.coerceIn(1_000, 5_000)
        readJob.set(scope.launchSafe(
            onFailure = { t ->
                error.value = t.message?.take(160) ?: t::class.java.simpleName
                state.value = TerminalSessionState.ERROR
                closeAll()
            }
        ) {
            try {
                val input: InputStream
                when (request.protocol) {
                    TerminalProtocol.SSH -> {
                        val jsch = JSch()
                        jsch.hostKeyRepository = PinningHostKeyRepository(knownHostStore, request.host, request.port, hostKeyVerifier)
                        if (request.authMode == SshAuthMode.PRIVATE_KEY && request.secret.privateKeyPem.isNotBlank()) {
                            val keyBytes = request.secret.privateKeyPem.toByteArray(StandardCharsets.UTF_8)
                            val passBytes = request.secret.passphrase.takeIf { it.isNotEmpty() }?.toByteArray(StandardCharsets.UTF_8)
                            jsch.addIdentity("pinglynx-mem-key", keyBytes, null, passBytes)
                            keyBytes.fill(0); passBytes?.fill(0)
                        }
                        val session = jsch.getSession(request.username, request.host.trim(), request.port)
                        sshSession.set(session)
                        if (request.authMode == SshAuthMode.PASSWORD) session.setPassword(request.secret.password)
                        session.setConfig(Properties().apply {
                            put("StrictHostKeyChecking", "yes")
                            put("PreferredAuthentications", "publickey,keyboard-interactive,password")
                            put("ForwardAgent", "no")
                        })
                        session.userInfo = NoPromptUserInfo(request.secret.password)
                        session.timeout = timeoutMs
                        session.connect(timeoutMs)
                        val channel = session.openChannel("shell") as ChannelShell
                        channel.setPtyType(request.termType.ifBlank { "vt100" })
                        channel.setXForwarding(false)
                        channel.setAgentForwarding(false)
                        sshChannel.set(channel)
                        input = channel.inputStream
                        activeOut.set(channel.outputStream)
                        channel.connect(timeoutMs)
                    }
                    TerminalProtocol.TELNET -> {
                        out.tryEmit("[WARN] Telnet is unencrypted plaintext. Prefer SSH whenever available.\r\n")
                        val socket = Socket()
                        telnetSocket.set(socket)
                        socket.connect(InetSocketAddress(request.host.trim(), request.port), timeoutMs)
                        socket.soTimeout = 0
                        input = socket.getInputStream()
                        activeOut.set(socket.getOutputStream())
                    }
                }
                state.value = TerminalSessionState.CONNECTED
                val buffer = ByteArray(4096)
                while (isActive && !closed.get()) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    if (request.protocol == TerminalProtocol.TELNET) {
                        val processed = TelnetIacCodec.processIncoming(buffer, read)
                        if (processed.replyBytes.isNotEmpty()) {
                            runCatching { activeOut.get()?.write(processed.replyBytes); activeOut.get()?.flush() }
                        }
                        if (processed.cleanBytes.isNotEmpty()) out.tryEmit(String(processed.cleanBytes, StandardCharsets.UTF_8))
                    } else {
                        out.tryEmit(String(buffer, 0, read, StandardCharsets.UTF_8))
                    }
                }
                if (!closed.get()) state.value = TerminalSessionState.DISCONNECTED
            } catch (_: CancellationException) {
                if (!closed.get()) state.value = TerminalSessionState.DISCONNECTED
            } finally {
                closeAll()
            }
        })

        val writer: suspend (ByteArray) -> Unit = { bytes ->
            withContext(dispatchers.io) { activeOut.get()?.let { os -> os.write(bytes); os.flush() } }
        }
        val resizer: (Int, Int) -> Unit = { cols, rows ->
            runCatching { sshChannel.get()?.setPtySize(cols, rows, cols * 8, rows * 16) }
        }
        return TerminalSessionHandle(out, state, error, writer, resizer, closeAll)
    }

    private class PinningHostKeyRepository(
        private val store: KnownHostStore,
        private val targetHost: String,
        private val targetPort: Int,
        private val verifier: HostKeyVerifier
    ) : HostKeyRepository {
        override fun check(host: String?, key: ByteArray?): Int {
            if (key == null) return HostKeyRepository.NOT_INCLUDED
            val fp = SshFingerprintUtil.sha256(key)
            val prev = store.getFingerprint(targetHost, targetPort)
            if (prev == fp) return HostKeyRepository.OK
            val status = if (prev == null) HostKeyStatus.UNKNOWN_NEW else HostKeyStatus.CHANGED_MISMATCH
            val challenge = HostKeyChallenge(targetHost, targetPort, HostKey(host ?: targetHost, key).type, fp, prev, status)
            return when (verifier.onVerify(challenge)) {
                HostKeyDecision.TRUST_AND_SAVE -> { store.saveFingerprint(targetHost, targetPort, fp); HostKeyRepository.OK }
                HostKeyDecision.ACCEPT_ONCE -> HostKeyRepository.OK
                HostKeyDecision.REJECT -> if (prev == null) HostKeyRepository.NOT_INCLUDED else HostKeyRepository.CHANGED
            }
        }
        override fun add(hostkey: HostKey?, ui: UserInfo?) {
            if (hostkey != null) store.saveFingerprint(targetHost, targetPort, SshFingerprintUtil.sha256(Base64.decode(hostkey.key, Base64.DEFAULT)))
        }
        override fun remove(host: String?, type: String?) { store.removeFingerprint(targetHost, targetPort) }
        override fun remove(host: String?, type: String?, key: ByteArray?) { store.removeFingerprint(targetHost, targetPort) }
        override fun getKnownHostsRepositoryID(): String = "pinglynx_known_hosts"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    private class NoPromptUserInfo(private val pw: String) : UserInfo {
        override fun getPassphrase(): String? = null
        override fun getPassword(): String = pw
        override fun promptPassword(message: String?): Boolean = pw.isNotEmpty()
        override fun promptPassphrase(message: String?): Boolean = false
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) {}
    }
}
