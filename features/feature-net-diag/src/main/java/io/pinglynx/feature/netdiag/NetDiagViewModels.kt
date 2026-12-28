package io.pinglynx.feature.netdiag

import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.network.DnsRecordType
import com.example.wiprober.engine.network.RdapStatus
import com.example.wiprober.mapper.engine.MapperSettings
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Pure-UDF controller for Ping probes using [SafeCoroutineScope]. */
class PingController(
    private val port: PingPort,
    private val settingsProvider: () -> MapperSettings = { MapperSettings() },
    initialHost: String = "",
    dispatcher: CoroutineDispatcher = Dispatchers.IO
) : Closeable {

    private val scope = SafeCoroutineScope("NetDiag.Ping", dispatcher)
    private val _state = MutableStateFlow(PingUiState(host = initialHost.trim()))
    val state: StateFlow<PingUiState> = _state.asStateFlow()
    private var activeJob: Job? = null

    fun setHost(host: String) {
        _state.update { it.copy(host = host, lastError = null) }
    }

    fun setCount(count: Int) {
        _state.update { it.copy(count = count.coerceIn(1, 50)) }
    }

    fun start() {
        val current = _state.value
        val target = current.host.trim()
        if (target.isEmpty()) {
            _state.update { it.copy(lastError = "Hôte requis") }
            return
        }
        activeJob?.cancel()
        val timeoutMs = settingsProvider().lanTimeoutMs.coerceIn(200, 15_000)
        _state.update { it.copy(isRunning = true, progress = null, lastError = null, degradedState = null) }
        activeJob = scope.launchSafe(
            onFailure = { error ->
                _state.update {
                    it.copy(
                        isRunning = false,
                        lastError = error.message ?: "Échec du ping",
                        degradedState = EngineState.Degraded(
                            code = DegradeCode.IO_ERROR,
                            reason = error.message ?: "Ping error"
                        )
                    )
                }
            }
        ) {
            try {
                port.runPing(target, current.count, timeoutMs).collect { sample ->
                    _state.update {
                        it.copy(
                            progress = sample,
                            isRunning = !sample.isComplete,
                            lastError = sample.error
                        )
                    }
                }
                _state.update { it.copy(isRunning = false) }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(isRunning = false) }
                throw cancelled
            }
        }
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
        _state.update { it.copy(isRunning = false) }
    }

    override fun close() {
        stop()
        scope.close()
    }
}

/** Pure-UDF controller for Traceroute probes using [SafeCoroutineScope]. */
class TracerouteController(
    private val port: TraceroutePort,
    private val settingsProvider: () -> MapperSettings = { MapperSettings() },
    initialHost: String = "",
    dispatcher: CoroutineDispatcher = Dispatchers.IO
) : Closeable {

    private val scope = SafeCoroutineScope("NetDiag.Traceroute", dispatcher)
    private val _state = MutableStateFlow(TracerouteUiState(host = initialHost.trim()))
    val state: StateFlow<TracerouteUiState> = _state.asStateFlow()
    private var activeJob: Job? = null

    fun setHost(host: String) {
        _state.update { it.copy(host = host, lastError = null) }
    }

    fun setMaxHops(maxHops: Int) {
        _state.update { it.copy(maxHops = maxHops.coerceIn(1, 64)) }
    }

    fun start() {
        val current = _state.value
        val target = current.host.trim()
        if (target.isEmpty()) {
            _state.update { it.copy(lastError = "Hôte requis") }
            return
        }
        activeJob?.cancel()
        val timeoutMs = settingsProvider().lanTimeoutMs.coerceIn(200, 15_000)
        _state.update { it.copy(isRunning = true, hops = emptyList(), lastError = null, degradedState = null) }
        activeJob = scope.launchSafe(
            onFailure = { error ->
                _state.update {
                    it.copy(
                        isRunning = false,
                        lastError = error.message ?: "Échec du traceroute",
                        degradedState = EngineState.Degraded(
                            code = DegradeCode.IO_ERROR,
                            reason = error.message ?: "Traceroute error"
                        )
                    )
                }
            }
        ) {
            try {
                port.runTraceroute(target, current.maxHops, timeoutMs).collect { hop ->
                    _state.update { it.copy(hops = it.hops + hop) }
                }
                _state.update { it.copy(isRunning = false) }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(isRunning = false) }
                throw cancelled
            }
        }
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
        _state.update { it.copy(isRunning = false) }
    }

    override fun close() {
        stop()
        scope.close()
    }
}

/** Pure-UDF controller for DNS wire queries and opt-in online RDAP lookups. */
class DnsRdapController(
    private val port: DnsRdapPort,
    private val settingsProvider: () -> MapperSettings = { MapperSettings() },
    initialQuery: String = "",
    defaultDns: String = "",
    dispatcher: CoroutineDispatcher = Dispatchers.IO
) : Closeable {

    private val scope = SafeCoroutineScope("NetDiag.DnsRdap", dispatcher)
    private val _state = MutableStateFlow(
        DnsRdapUiState(query = initialQuery.trim(), defaultDns = defaultDns.trim())
    )
    val state: StateFlow<DnsRdapUiState> = _state.asStateFlow()
    private var activeJob: Job? = null

    fun setQuery(query: String) {
        _state.update { it.copy(query = query, lastError = null) }
    }

    fun setMode(mode: DnsRdapMode) {
        _state.update { it.copy(mode = mode, lastError = null) }
    }

    fun setRecordType(type: DnsRecordType) {
        _state.update { it.copy(recordType = type) }
    }

    fun setForceTcp(forceTcp: Boolean) {
        _state.update { it.copy(forceTcp = forceTcp) }
    }

    fun setAllowOnlineRdap(allow: Boolean) {
        _state.update { it.copy(allowOnlineRdap = allow) }
    }

    fun runQuery() {
        val current = _state.value
        val target = current.query.trim()
        if (target.isEmpty()) {
            _state.update { it.copy(lastError = "Domaine ou IP requis") }
            return
        }
        activeJob?.cancel()
        val settings = settingsProvider()
        val server = settings.customDnsServer.trim().ifEmpty { current.defaultDns.ifEmpty { null } }
        val timeoutMs = settings.lanTimeoutMs.coerceIn(500, 15_000)
        _state.update { it.copy(busy = true, lastError = null, degradedState = null) }
        activeJob = scope.launchSafe(
            onFailure = { error ->
                _state.update {
                    it.copy(
                        busy = false,
                        lastError = error.message ?: "Échec de la requête",
                        degradedState = EngineState.Degraded(
                            code = DegradeCode.IO_ERROR,
                            reason = error.message ?: "DNS/RDAP error"
                        )
                    )
                }
            }
        ) {
            try {
                when (current.mode) {
                    DnsRdapMode.DNS -> {
                        val result = port.queryDns(
                            query = target,
                            recordType = current.recordType,
                            server = server,
                            forceTcp = current.forceTcp,
                            timeoutMs = timeoutMs
                        )
                        _state.update {
                            it.copy(
                                busy = false,
                                dnsResult = result,
                                lastError = result.error
                            )
                        }
                    }

                    DnsRdapMode.RDAP -> {
                        val result = port.queryRdap(
                            query = target,
                            allowOnline = current.allowOnlineRdap
                        )
                        val degraded = if (result.status == RdapStatus.NETWORK_ERROR) {
                            EngineState.Degraded(
                                code = DegradeCode.IO_ERROR,
                                reason = result.error ?: "RDAP network error"
                            )
                        } else {
                            null
                        }
                        _state.update {
                            it.copy(
                                busy = false,
                                rdapResult = result,
                                lastError = result.error,
                                degradedState = degraded
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(busy = false) }
                throw cancelled
            }
        }
    }

    override fun close() {
        activeJob?.cancel()
        scope.close()
    }
}
