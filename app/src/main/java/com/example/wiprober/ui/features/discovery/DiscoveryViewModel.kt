package com.example.wiprober.ui.features.discovery

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.LanHostDao
import com.example.wiprober.engine.network.DiscoveredLanHost
import com.example.wiprober.engine.network.LanDiscoveryEngine
import com.example.wiprober.engine.network.NetToolsEngine
import com.example.wiprober.engine.network.PortScannerEngine
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.google.gson.GsonBuilder
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Immutable UI state for [DiscoveryScreen]. */
data class DiscoveryUiState(
    val cidr: String = "192.168.1.0/24",
    val isScanning: Boolean = false,
    val scannedCount: Int = 0,
    val totalCount: Int = 0,
    val hosts: List<DiscoveredLanHost> = emptyList(),
    val searchQuery: String = "",
    val selectedTag: String? = null,
    val selectedHost: DiscoveredLanHost? = null,
    val toolTitle: String = "",
    val toolLines: List<String> = emptyList(),
    val isToolRunning: Boolean = false,
    val error: String? = null
) {
    val filteredHosts: List<DiscoveredLanHost>
        get() {
            val q = searchQuery.trim().lowercase(Locale.ROOT)
            val tag = selectedTag?.lowercase(Locale.ROOT)
            return hosts.filter { h ->
                val matchesQuery = q.isEmpty() ||
                    q in h.ip.lowercase(Locale.ROOT) ||
                    q in h.hostname.lowercase(Locale.ROOT) ||
                    q in h.vendor.lowercase(Locale.ROOT) ||
                    q in (h.mac?.lowercase(Locale.ROOT).orEmpty())
                val matchesTag = tag == null ||
                    h.serviceTags.any { tag in it.lowercase(Locale.ROOT) } ||
                    h.discoveredBy.any { tag in it.name.lowercase(Locale.ROOT) } ||
                    (tag == "ssh" && 22 in h.openPorts) ||
                    (tag == "http" && (80 in h.openPorts || 443 in h.openPorts || 8080 in h.openPorts)) ||
                    (tag == "smb" && (139 in h.openPorts || 445 in h.openPorts)) ||
                    (tag == "printer" && 9100 in h.openPorts)
                matchesQuery && matchesTag
            }
        }
}

/** UDF ViewModel orchestrating LAN discovery, Room persistence, port scan, and NetTools actions. */
class DiscoveryViewModel(
    private val discoveryEngine: LanDiscoveryEngine,
    private val portScanner: PortScannerEngine,
    private val netTools: NetToolsEngine,
    private val lanHostDao: LanHostDao,
    private val settingsRepo: MapperSettingsRepository
) : ViewModel() {

    private val _state = MutableStateFlow(DiscoveryUiState())
    val state: StateFlow<DiscoveryUiState> = _state.asStateFlow()
    private val gson = GsonBuilder().setPrettyPrinting().create()

    private var scanJob: Job? = null
    private var toolJob: Job? = null

    init {
        viewModelScope.launch {
            val settings = settingsRepo.load()
            val cached = lanHostDao.getAll(256).map { r ->
                DiscoveredLanHost(
                    ip = r.ip, mac = r.mac, hostname = r.hostname, vendor = r.vendor,
                    serviceTags = r.serviceTags.toSet(), openPorts = r.openPorts.toSet(), lastSeenMs = r.lastSeenMs
                )
            }
            val detected = discoveryEngine.detectLocalCidr() ?: settings.lanCidr
            _state.update { it.copy(cidr = detected, hosts = cached) }
        }
    }

    fun startScan(cidrOverride: String? = null) {
        stopScan()
        val requested = (cidrOverride ?: _state.value.cidr).trim()
        scanJob = viewModelScope.launch {
            val settings = settingsRepo.load()
            _state.update { it.copy(cidr = requested, isScanning = true, scannedCount = 0, error = null) }
            discoveryEngine.discover(settings, requested).collect { p ->
                _state.update {
                    it.copy(
                        cidr = p.cidr,
                        isScanning = !p.isComplete,
                        scannedCount = p.scannedCount,
                        totalCount = p.totalCount,
                        hosts = p.hosts,
                        error = p.error
                    )
                }
                if (p.isComplete && p.hosts.isNotEmpty()) {
                    lanHostDao.upsertAll(p.hosts.map { it.toRecord() })
                }
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        _state.update { it.copy(isScanning = false) }
    }

    fun updateCidr(value: String) = _state.update { it.copy(cidr = value) }
    fun updateSearch(query: String) = _state.update { it.copy(searchQuery = query) }
    fun selectTag(tag: String?) = _state.update { it.copy(selectedTag = if (it.selectedTag == tag) null else tag) }
    fun selectHost(host: DiscoveredLanHost?) {
        toolJob?.cancel()
        _state.update { it.copy(selectedHost = host, toolTitle = "", toolLines = emptyList(), isToolRunning = false) }
    }

    fun runPortScan(ip: String) {
        toolJob?.cancel()
        toolJob = viewModelScope.launch {
            val settings = settingsRepo.load()
            _state.update { it.copy(toolTitle = "Port Scan · $ip", toolLines = listOf("Scan en cours…"), isToolRunning = true) }
            portScanner.scan(ip, settings).collect { p ->
                val lines = if (p.error != null) listOf("Erreur: ${p.error}") else buildList {
                    add("${p.scannedCount}/${p.totalCount} ports · ${p.openPorts.size} ouverts${if (p.isComplete) " (terminé)" else ""}")
                    p.openPorts.forEach { o ->
                        val banner = if (o.banner.isNotEmpty()) " — ${o.banner}" else ""
                        add(":${o.port}  ${o.serviceName} (${o.latencyMs}ms)$banner")
                    }
                }
                _state.update { it.copy(toolLines = lines, isToolRunning = !p.isComplete) }
                if (p.isComplete && p.openPorts.isNotEmpty()) {
                    val ports = p.openPorts.map { it.port }.toSet()
                    _state.update { st ->
                        val updated = st.hosts.map { if (it.ip == ip) it.copy(openPorts = it.openPorts + ports) else it }
                        st.copy(hosts = updated, selectedHost = updated.firstOrNull { it.ip == ip })
                    }
                    _state.value.hosts.firstOrNull { it.ip == ip }?.let { lanHostDao.upsert(it.toRecord()) }
                }
            }
        }
    }

    fun runPing(ip: String) {
        toolJob?.cancel()
        toolJob = viewModelScope.launch {
            _state.update { it.copy(toolTitle = "Ping · $ip", toolLines = listOf("Ping…"), isToolRunning = true) }
            netTools.ping(ip, count = 4).collect { p ->
                val lines = if (p.error != null) listOf("Erreur: ${p.error}") else buildList {
                    p.samples.forEach { s ->
                        val txt = if (s.reachable) "seq=${s.seq} ${s.ip} time=${String.format(Locale.US, "%.1f", s.rttMs ?: 0.0)}ms ttl=${s.ttl ?: "-"}" else "seq=${s.seq} timeout"
                        add(txt)
                    }
                    val st = p.stats
                    add(String.format(Locale.US, "Loss %.0f%% · avg %.1f / mdev %.1f ms", st.lossPercent, st.avgMs ?: 0.0, st.mdevMs ?: 0.0))
                }
                _state.update { it.copy(toolLines = lines, isToolRunning = !p.isComplete) }
            }
        }
    }

    fun runTraceroute(ip: String) {
        toolJob?.cancel()
        val acc = ArrayList<String>()
        toolJob = viewModelScope.launch {
            _state.update { it.copy(toolTitle = "Traceroute · $ip", toolLines = listOf("Trace…"), isToolRunning = true) }
            netTools.traceroute(ip, maxHops = 16).collect { hop ->
                val line = if (hop.timedOut) "${hop.ttl}  * * *" else String.format(
                    Locale.US, "%2d  %s%s  %.1fms",
                    hop.ttl, hop.ip ?: "?", hop.hostname?.let { " ($it)" }.orEmpty(), hop.rttMs ?: 0.0
                )
                acc.add(line)
                _state.update { it.copy(toolLines = acc.toList()) }
            }
            _state.update { it.copy(isToolRunning = false) }
        }
    }

    fun sendWol(host: DiscoveredLanHost) {
        val mac = host.mac
        if (mac.isNullOrBlank()) {
            _state.update { it.copy(toolTitle = "WOL", toolLines = listOf("MAC inconnue pour ${host.ip}")) }
            return
        }
        viewModelScope.launch {
            val res = netTools.sendWakeOnLan(mac)
            val msg = if (res.isSuccess) "Magic packet envoyé à $mac (UDP/9)" else "Échec WOL: ${res.failureOrNull()?.message}"
            _state.update { it.copy(toolTitle = "WOL · $mac", toolLines = listOf(msg), isToolRunning = false) }
        }
    }

    fun exportCsv(): String = buildString {
        appendLine("ip,mac,hostname,vendor,services,open_ports,rtt_ms")
        for (h in _state.value.filteredHosts) {
            appendLine(listOf(h.ip, h.mac.orEmpty(), h.hostname, h.vendor, h.serviceTags.joinToString("|"), h.openPorts.sorted().joinToString("|"), h.rttMs?.toString().orEmpty()).joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" })
        }
    }

    fun exportJson(): String = gson.toJson(_state.value.filteredHosts.map { it.toRecord() })

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val app = context.applicationContext
            return DiscoveryViewModel(
                LanDiscoveryEngine(app),
                PortScannerEngine(),
                NetToolsEngine(),
                AppDatabase.getInstance(app).lanHostDao(),
                MapperSettingsRepository(app)
            ) as T
        }
    }
}
