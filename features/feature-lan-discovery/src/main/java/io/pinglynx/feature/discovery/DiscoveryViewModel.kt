package io.pinglynx.feature.discovery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.core.system.safeCoroutineScope
import java.util.Locale
import kotlin.math.PI
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Deterministic category-ring topology builder shared by 2D Radial and 3D Orbit views.
 * Pure Kotlin, zero Android SDK dependency.
 */
fun buildTopologyNodes(
    hosts: List<DiscoveredHostDto>,
    knownByKey: Map<String, KnownDeviceDto> = emptyMap()
): List<TopologyNodeDto> {
    if (hosts.isEmpty()) return emptyList()
    val sorted = hosts.sortedWith(compareBy<DiscoveredHostDto> { ipv4SortKey(it.ip) }.thenBy { it.ip })
    val gatewayIp = sorted.firstOrNull { it.ip.endsWith(".1") || it.ip.endsWith(".254") }?.ip
        ?: sorted.first().ip

    val grouped = LinkedHashMap<Int, MutableList<DiscoveredHostDto>>()
    var gatewayHost: DiscoveredHostDto? = null

    for (host in sorted) {
        if (host.ip == gatewayIp && gatewayHost == null) {
            gatewayHost = host
            continue
        }
        val ring = when (host.category) {
            DeviceCategoryDto.NETWORK_INFRA -> 1
            DeviceCategoryDto.COMPUTE_SERVER, DeviceCategoryDto.OFFICE_COMMS -> 2
            else -> 3
        }
        grouped.getOrPut(ring) { ArrayList() }.add(host)
    }

    val out = ArrayList<TopologyNodeDto>(sorted.size)
    gatewayHost?.let { gw ->
        val known = lookupKnown(gw, knownByKey)
        out.add(
            TopologyNodeDto(
                host = gw, label = known?.label?.ifBlank { null } ?: gw.hostname.ifBlank { gw.ip },
                typeLabel = gw.deviceTypeLabel.ifBlank { "Gateway" }, category = gw.category,
                status = statusFor(known, isDefaultTrusted = true), isGateway = true,
                ringIndex = 0, angleRad = 0f, zOffset = 0f
            )
        )
    }

    for (ring in listOf(1, 2, 3)) {
        val members = grouped[ring] ?: continue
        val step = (2.0 * PI / members.size.coerceAtLeast(1)).toFloat()
        val ringPhase = ring * 0.42f
        members.forEachIndexed { idx, host ->
            val known = lookupKnown(host, knownByKey)
            val z = ((idx % 3) - 1) * (if (ring == 3) 0.24f else 0.14f)
            out.add(
                TopologyNodeDto(
                    host = host,
                    label = known?.label?.ifBlank { null } ?: host.hostname.ifBlank { host.ip.substringAfterLast('.') },
                    typeLabel = host.deviceTypeLabel.ifBlank { host.category.name }, category = host.category,
                    status = statusFor(known, isDefaultTrusted = false), isGateway = false,
                    ringIndex = ring, angleRad = ringPhase + idx * step, zOffset = z
                )
            )
        }
    }
    return out
}

private fun ipv4SortKey(ip: String): Long {
    val parts = ip.trim().split('.')
    if (parts.size != 4) return Long.MAX_VALUE
    var acc = 0L
    for (p in parts) {
        val n = p.toIntOrNull() ?: return Long.MAX_VALUE
        acc = (acc shl 8) or (n and 0xFF).toLong()
    }
    return acc
}

private fun lookupKnown(host: DiscoveredHostDto, map: Map<String, KnownDeviceDto>): KnownDeviceDto? {
    val macKey = host.mac?.trim()?.uppercase(Locale.ROOT)
    if (!macKey.isNullOrEmpty() && map.containsKey(macKey)) return map[macKey]
    return map["IP:${host.ip.trim()}"]
}

private fun statusFor(known: KnownDeviceDto?, isDefaultTrusted: Boolean): TopologyNodeStatus = when {
    known != null && !known.isOnline -> TopologyNodeStatus.OFFLINE
    known?.watched == true -> TopologyNodeStatus.WATCHED
    known?.trust == TrustStatus.TRUSTED -> TopologyNodeStatus.TRUSTED
    known?.trust == TrustStatus.UNKNOWN -> TopologyNodeStatus.UNKNOWN
    isDefaultTrusted -> TopologyNodeStatus.TRUSTED
    else -> TopologyNodeStatus.UNKNOWN
}

/**
 * Pure-JVM ViewModel for LAN Discovery, deterministic 2D/3D topology, Guard tracking,
 * and CSV/JSON export. Uses [SafeCoroutineScope] and never references Android Context.
 */
class DiscoveryViewModel(
    private val deps: DiscoveryDependencies
) : ViewModel() {

    private val scope: SafeCoroutineScope = safeCoroutineScope(
        tag = "DiscoveryViewModel",
        dispatcher = deps.dispatchers.main
    )

    private val _state = MutableStateFlow(DiscoveryUiState())
    val state: StateFlow<DiscoveryUiState> = _state.asStateFlow()

    private val _guardState = MutableStateFlow(GuardUiState())
    val guardState: StateFlow<GuardUiState> = _guardState.asStateFlow()

    private var scanJob: Job? = null
    private var knownByKey: Map<String, KnownDeviceDto> = emptyMap()

    init {
        scope.launchSafe {
            val cached = withContext(deps.dispatchers.io) {
                runSafe(ErrorCode.IO_FAILURE) { deps.lanDiscovery.loadCachedHosts() }.getOrNull().orEmpty()
            }
            val detected = withContext(deps.dispatchers.io) {
                runSafe(ErrorCode.INTERNAL) { deps.lanDiscovery.detectLocalCidr() }.getOrNull()
            }
            _state.update { cur ->
                val hosts = cur.hosts.ifEmpty { cached }
                cur.copy(cidr = detected ?: cur.cidr, hosts = hosts, topologyNodes = buildTopologyNodes(hosts, knownByKey))
            }
        }
        scope.launchSafe {
            deps.networkGuard.state.collect { snap ->
                knownByKey = indexKnownDevices(snap.devices)
                _guardState.update {
                    it.copy(
                        devices = snap.devices, newDeviceCount = snap.newDeviceCount,
                        isScheduled = snap.isScheduled, scheduleIntervalMinutes = snap.scheduleIntervalMinutes,
                        lastScanMs = snap.lastScanMs, engineState = snap.engineState
                    )
                }
                _state.update { cur ->
                    cur.copy(
                        topologyNodes = buildTopologyNodes(cur.hosts, knownByKey),
                        engineState = if (snap.engineState is EngineState.Degraded) snap.engineState else cur.engineState
                    )
                }
            }
        }
    }

    fun startScan(cidrOverride: String? = null) {
        stopScan()
        val requested = (cidrOverride ?: _state.value.cidr).trim()
        if (!DiscoveryValidators.isValidCidr(requested)) {
            _state.update { it.copy(cidr = requested, isScanning = false, error = "CIDR invalide : $requested") }
            return
        }
        _state.update { it.copy(cidr = requested, isScanning = true, scannedCount = 0, error = null, engineState = EngineState.Running) }
        scanJob = scope.launchSafe(
            dispatcher = deps.dispatchers.io,
            onFailure = { err -> _state.update { it.copy(isScanning = false, error = err.message ?: "Erreur de scan") } }
        ) {
            deps.lanDiscovery.discover(requested).collect { p ->
                val nodes = buildTopologyNodes(p.hosts, knownByKey)
                _state.update {
                    it.copy(
                        cidr = p.cidr, isScanning = !p.isComplete, scannedCount = p.scannedCount,
                        totalCount = p.totalCount, hosts = p.hosts, topologyNodes = nodes,
                        engineState = if (p.isComplete) EngineState.Idle else EngineState.Running, error = p.error
                    )
                }
                if (p.isComplete && p.hosts.isNotEmpty()) runSafe(ErrorCode.IO_FAILURE) { deps.lanDiscovery.saveHosts(p.hosts) }
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        _state.update { it.copy(isScanning = false, engineState = EngineState.Idle) }
    }

    fun updateCidr(value: String) = _state.update { it.copy(cidr = value) }
    fun updateSearch(query: String) = _state.update { it.copy(searchQuery = query) }
    fun selectCategory(category: DiscoveryFilterCategory?) =
        _state.update { it.copy(selectedCategory = if (it.selectedCategory == category) null else category) }
    fun selectTag(tag: String?) =
        _state.update { it.copy(selectedTag = if (it.selectedTag == tag) null else tag) }
    fun selectHost(host: DiscoveredHostDto?) = _state.update { it.copy(selectedHost = host) }
    fun setTopologyMode(mode: TopologyViewMode) = _state.update { it.copy(topologyMode = mode) }

    fun refreshGuard() {
        scope.launchSafe(dispatcher = deps.dispatchers.io) {
            _guardState.update { it.copy(isRefreshing = true, error = null) }
            when (val res = deps.networkGuard.refresh()) {
                is AppResult.Success -> _guardState.update {
                    it.copy(
                        isRefreshing = false, devices = res.value.devices, newDeviceCount = res.value.newDeviceCount,
                        isScheduled = res.value.isScheduled, scheduleIntervalMinutes = res.value.scheduleIntervalMinutes,
                        lastScanMs = res.value.lastScanMs, engineState = res.value.engineState
                    )
                }
                is AppResult.Failure -> _guardState.update {
                    it.copy(isRefreshing = false, error = res.message)
                }
            }
        }
    }

    fun setDeviceTrust(key: String, trust: TrustStatus) {
        scope.launchSafe(dispatcher = deps.dispatchers.io) {
            val res = deps.networkGuard.setTrust(key, trust)
            if (res is AppResult.Failure) _guardState.update { it.copy(error = res.message) }
        }
    }

    fun setDeviceWatched(key: String, watched: Boolean) {
        scope.launchSafe(dispatcher = deps.dispatchers.io) {
            val res = deps.networkGuard.setWatched(key, watched)
            if (res is AppResult.Failure) _guardState.update { it.copy(error = res.message) }
        }
    }

    fun renameDevice(key: String, label: String) {
        scope.launchSafe(dispatcher = deps.dispatchers.io) {
            val res = deps.networkGuard.renameDevice(key, label.trim())
            if (res is AppResult.Failure) _guardState.update { it.copy(error = res.message) }
        }
    }

    fun setGuardSchedule(enabled: Boolean, intervalMinutes: Int = 15) {
        scope.launchSafe(dispatcher = deps.dispatchers.io) {
            val safeInterval = intervalMinutes.coerceAtLeast(1)
            val res = deps.networkGuard.setSchedule(enabled, safeInterval)
            if (res is AppResult.Failure) _guardState.update { it.copy(error = res.message) }
        }
    }

    fun exportCsv(): String = buildString {
        appendLine("ip,mac,hostname,vendor,category,services,open_ports,rtt_ms")
        for (h in _state.value.filteredHosts) {
            val cols = listOf(
                h.ip, h.mac.orEmpty(), h.hostname, h.vendor, h.category.name,
                h.serviceTags.sorted().joinToString("|"), h.openPorts.sorted().joinToString("|"), h.rttMs?.toString().orEmpty()
            )
            appendLine(cols.joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" })
        }
    }

    fun exportJson(): String = buildString {
        append('[')
        val list = _state.value.filteredHosts
        list.forEachIndexed { idx, h ->
            if (idx > 0) append(',')
            append('{')
            append("\"ip\":").append(jsonStr(h.ip)).append(',')
            append("\"mac\":").append(h.mac?.let(::jsonStr) ?: "null").append(',')
            append("\"hostname\":").append(jsonStr(h.hostname)).append(',')
            append("\"vendor\":").append(jsonStr(h.vendor)).append(',')
            append("\"category\":").append(jsonStr(h.category.name)).append(',')
            append("\"services\":[").append(h.serviceTags.sorted().joinToString(",", transform = ::jsonStr)).append("],")
            append("\"openPorts\":[").append(h.openPorts.sorted().joinToString(",")).append("],")
            append("\"rttMs\":").append(h.rttMs?.toString() ?: "null")
            append('}')
        }
        append(']')
    }

    private fun indexKnownDevices(devices: List<KnownDeviceDto>): Map<String, KnownDeviceDto> {
        val map = LinkedHashMap<String, KnownDeviceDto>(devices.size * 2)
        for (d in devices) {
            map[d.key] = d
            d.mac?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { map[it] = d }
            if (d.ip.isNotBlank()) map["IP:${d.ip.trim()}"] = d
        }
        return map
    }

    private fun jsonStr(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    override fun onCleared() {
        stopScan()
        scope.close()
        super.onCleared()
    }

    companion object {
        fun factory(deps: DiscoveryDependencies): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    DiscoveryViewModel(deps) as T
            }
    }
}
