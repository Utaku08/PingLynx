package io.pinglynx.feature.discovery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.core.system.safeCoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Pure-JVM ViewModel owning the 6 discovery tools:
 * Port Scan, UPnP/mDNS, NetBIOS/LLMNR, IP Geolocation (opt-in), MAC OUI lookup, and Wake-on-LAN.
 */
class DiscoveryToolsViewModel(
    private val deps: DiscoveryDependencies
) : ViewModel() {

    private val scope: SafeCoroutineScope = safeCoroutineScope(
        tag = "DiscoveryToolsViewModel",
        dispatcher = deps.dispatchers.main
    )

    private val _state = MutableStateFlow(DiscoveryToolsUiState())
    val state: StateFlow<DiscoveryToolsUiState> = _state.asStateFlow()

    private var portScanJob: Job? = null
    private var upnpJob: Job? = null
    private var netbiosJob: Job? = null
    private var ipGeoJob: Job? = null
    private var ouiJob: Job? = null
    private var wolJob: Job? = null

    fun startPortScan(ip: String, ports: List<Int> = emptyList()) {
        stopPortScan()
        val target = ip.trim()
        if (!DiscoveryValidators.isValidIpv4(target)) {
            _state.update { it.copy(portScanTarget = target, isPortScanning = false, portScanComplete = false, portScanError = "IP invalide : $target") }
            return
        }
        _state.update {
            it.copy(
                portScanTarget = target, isPortScanning = true, portScanScanned = 0,
                portScanTotal = ports.size, openPorts = emptyList(), portScanComplete = false, portScanError = null
            )
        }
        portScanJob = scope.launchSafe(
            dispatcher = deps.dispatchers.io,
            onFailure = { err ->
                _state.update {
                    it.copy(isPortScanning = false, portScanComplete = false, portScanError = err.message ?: "Erreur Port Scan")
                }
            }
        ) {
            deps.portScanner.scan(target, ports).collect { progress ->
                _state.update {
                    it.copy(
                        portScanTarget = progress.targetIp,
                        isPortScanning = !progress.isComplete,
                        portScanScanned = progress.scannedCount,
                        portScanTotal = progress.totalCount,
                        openPorts = progress.openPorts,
                        portScanComplete = progress.isComplete && progress.error == null,
                        portScanError = progress.error
                    )
                }
            }
        }
    }

    fun stopPortScan() {
        portScanJob?.cancel()
        portScanJob = null
        _state.update { it.copy(isPortScanning = false) }
    }

    fun startUpnpMdns(timeoutMs: Long = 3_000L) {
        stopUpnpMdns()
        val safeTimeout = timeoutMs.coerceIn(500L, 15_000L)
        _state.update { it.copy(isUpnpScanning = true, upnpRecords = emptyList(), upnpError = null) }
        upnpJob = scope.launchSafe(
            dispatcher = deps.dispatchers.io,
            onFailure = { err ->
                _state.update { it.copy(isUpnpScanning = false, upnpError = err.message ?: "Erreur UPnP/mDNS") }
            }
        ) {
            deps.lookupAndWol.discoverUpnpMdns(safeTimeout).collect { records ->
                _state.update { it.copy(upnpRecords = records) }
            }
            _state.update { it.copy(isUpnpScanning = false) }
        }
    }

    fun stopUpnpMdns() {
        upnpJob?.cancel()
        upnpJob = null
        _state.update { it.copy(isUpnpScanning = false) }
    }

    fun startNetbiosLlmnr(cidr: String? = null) {
        stopNetbiosLlmnr()
        val trimmed = cidr?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed != null && !DiscoveryValidators.isValidCidr(trimmed)) {
            _state.update { it.copy(isNetbiosScanning = false, netbiosError = "CIDR invalide : $trimmed") }
            return
        }
        _state.update { it.copy(isNetbiosScanning = true, netbiosRecords = emptyList(), netbiosError = null) }
        netbiosJob = scope.launchSafe(
            dispatcher = deps.dispatchers.io,
            onFailure = { err ->
                _state.update { it.copy(isNetbiosScanning = false, netbiosError = err.message ?: "Erreur NetBIOS/LLMNR") }
            }
        ) {
            deps.lookupAndWol.discoverNetbiosLlmnr(trimmed).collect { records ->
                _state.update { it.copy(netbiosRecords = records) }
            }
            _state.update { it.copy(isNetbiosScanning = false) }
        }
    }

    fun stopNetbiosLlmnr() {
        netbiosJob?.cancel()
        netbiosJob = null
        _state.update { it.copy(isNetbiosScanning = false) }
    }

    fun updateIpGeoQuery(query: String) = _state.update { it.copy(ipGeoQuery = query, ipGeoError = null) }
    fun setIpGeoOptIn(enabled: Boolean) = _state.update { it.copy(ipGeoOptIn = enabled, ipGeoError = null) }

    fun lookupIpGeo(targetOverride: String? = null, optInOverride: Boolean? = null) {
        ipGeoJob?.cancel()
        val target = (targetOverride ?: _state.value.ipGeoQuery).trim()
        val optIn = optInOverride ?: _state.value.ipGeoOptIn
        if (!optIn) {
            _state.update {
                it.copy(
                    ipGeoQuery = target,
                    ipGeoOptIn = false,
                    isIpGeoLoading = false,
                    ipGeoResult = null,
                    ipGeoError = "Opt-in requis avant toute requête de géolocalisation IP."
                )
            }
            return
        }
        if (target.isEmpty()) {
            _state.update { it.copy(isIpGeoLoading = false, ipGeoError = "Adresse IP ou domaine requis.") }
            return
        }
        _state.update {
            it.copy(ipGeoQuery = target, ipGeoOptIn = true, isIpGeoLoading = true, ipGeoError = null)
        }
        ipGeoJob = scope.launchSafe(dispatcher = deps.dispatchers.io) {
            when (val res = deps.lookupAndWol.lookupIpGeo(target, userOptIn = true)) {
                is AppResult.Success -> _state.update { it.copy(isIpGeoLoading = false, ipGeoResult = res.value, ipGeoError = null) }
                is AppResult.Failure -> _state.update { it.copy(isIpGeoLoading = false, ipGeoResult = null, ipGeoError = res.message) }
            }
        }
    }

    fun updateOuiQuery(mac: String) = _state.update { it.copy(ouiQuery = mac, ouiError = null) }

    fun lookupMacOui(macOverride: String? = null) {
        ouiJob?.cancel()
        val raw = (macOverride ?: _state.value.ouiQuery).trim()
        val normalized = DiscoveryValidators.normalizeMac(raw)
        if (normalized == null) {
            _state.update { it.copy(ouiQuery = raw, isOuiLoading = false, ouiResult = null, ouiError = "Adresse MAC invalide : $raw") }
            return
        }
        _state.update { it.copy(ouiQuery = normalized, isOuiLoading = true, ouiError = null) }
        ouiJob = scope.launchSafe(dispatcher = deps.dispatchers.io) {
            when (val res = deps.lookupAndWol.lookupMacOui(normalized)) {
                is AppResult.Success -> _state.update { it.copy(isOuiLoading = false, ouiResult = res.value, ouiError = null) }
                is AppResult.Failure -> _state.update { it.copy(isOuiLoading = false, ouiResult = null, ouiError = res.message) }
            }
        }
    }

    fun updateWolTarget(mac: String, broadcastIp: String = _state.value.wolBroadcast, port: Int = _state.value.wolPort) {
        _state.update { it.copy(wolMac = mac, wolBroadcast = broadcastIp, wolPort = port, wolError = null) }
    }

    fun sendWakeOnLan(
        macOverride: String? = null,
        broadcastOverride: String? = null,
        portOverride: Int? = null
    ) {
        wolJob?.cancel()
        val rawMac = (macOverride ?: _state.value.wolMac).trim()
        val broadcast = (broadcastOverride ?: _state.value.wolBroadcast).trim().ifEmpty { "255.255.255.255" }
        val port = portOverride ?: _state.value.wolPort
        val normalized = DiscoveryValidators.normalizeMac(rawMac)
        if (normalized == null) {
            _state.update { it.copy(wolMac = rawMac, isWolSending = false, wolResult = null, wolError = "Adresse MAC invalide : $rawMac") }
            return
        }
        if (port !in 1..65535) {
            _state.update { it.copy(isWolSending = false, wolResult = null, wolError = "Port UDP invalide : $port") }
            return
        }
        _state.update {
            it.copy(wolMac = normalized, wolBroadcast = broadcast, wolPort = port, isWolSending = true, wolError = null)
        }
        wolJob = scope.launchSafe(dispatcher = deps.dispatchers.io) {
            when (val res = deps.lookupAndWol.sendWakeOnLan(normalized, broadcast, port)) {
                is AppResult.Success -> _state.update { it.copy(isWolSending = false, wolResult = res.value, wolError = null) }
                is AppResult.Failure -> _state.update { it.copy(isWolSending = false, wolResult = null, wolError = res.message) }
            }
        }
    }

    fun stopAll() {
        portScanJob?.cancel(); portScanJob = null
        upnpJob?.cancel(); upnpJob = null
        netbiosJob?.cancel(); netbiosJob = null
        ipGeoJob?.cancel(); ipGeoJob = null
        ouiJob?.cancel(); ouiJob = null
        wolJob?.cancel(); wolJob = null
        _state.update {
            it.copy(
                isPortScanning = false,
                isUpnpScanning = false,
                isNetbiosScanning = false,
                isIpGeoLoading = false,
                isOuiLoading = false,
                isWolSending = false
            )
        }
    }

    override fun onCleared() {
        stopAll()
        scope.close()
        super.onCleared()
    }

    companion object {
        fun factory(deps: DiscoveryDependencies): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    DiscoveryToolsViewModel(deps) as T
            }
    }
}
