package io.pinglynx.feature.discovery

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class DiscoverySource { ARP, ICMP, TCP, MDNS, SSDP, NETBIOS, LLMNR, CACHE }

enum class DeviceCategoryDto {
    NETWORK_INFRA, COMPUTE_SERVER, OFFICE_COMMS, MOBILE_PERSONAL, IOT_MEDIA, SECURITY_CAMERA, UNKNOWN
}

enum class DiscoveryFilterCategory(val tag: String, val label: String) {
    INFRA("infra", "Infra"), SERVER("server", "Serveur"), MOBILE("mobile", "Mobile"),
    PRINTER("printer", "Imprimante"), CAMERA("camera", "Caméra"), IOT("iot", "IoT / Media"),
    SSH("ssh", "SSH"), HTTP("http", "HTTP"), SMB("smb", "SMB")
}

/** Immutable discovered LAN host DTO (pure JVM, zero engine/storage dependency). */
data class DiscoveredHostDto(
    val ip: String,
    val mac: String? = null,
    val hostname: String = "",
    val vendor: String = "",
    val serviceTags: Set<String> = emptySet(),
    val openPorts: Set<Int> = emptySet(),
    val discoveredBy: Set<DiscoverySource> = emptySet(),
    val rttMs: Double? = null,
    val category: DeviceCategoryDto = DeviceCategoryDto.UNKNOWN,
    val deviceTypeLabel: String = "",
    val lastSeenMs: Long = 0L
) {
    fun matchesQuery(rawQuery: String): Boolean {
        val q = rawQuery.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return true
        return q in ip.lowercase(Locale.ROOT) ||
            q in hostname.lowercase(Locale.ROOT) ||
            q in vendor.lowercase(Locale.ROOT) ||
            q in mac.orEmpty().lowercase(Locale.ROOT) ||
            q in deviceTypeLabel.lowercase(Locale.ROOT)
    }

    fun matchesCategory(cat: DiscoveryFilterCategory): Boolean = when (cat) {
        DiscoveryFilterCategory.INFRA ->
            category == DeviceCategoryDto.NETWORK_INFRA ||
                ip.endsWith(".1") || ip.endsWith(".254") ||
                hasTag("router", "gateway", "switch", "ap", "infra")
        DiscoveryFilterCategory.SERVER ->
            category == DeviceCategoryDto.COMPUTE_SERVER || hasTag("server", "nas", "pc", "compute")
        DiscoveryFilterCategory.MOBILE ->
            category == DeviceCategoryDto.MOBILE_PERSONAL || hasTag("mobile", "phone", "tablet")
        DiscoveryFilterCategory.PRINTER ->
            category == DeviceCategoryDto.OFFICE_COMMS || 9100 in openPorts || 631 in openPorts ||
                hasTag("printer", "ipp")
        DiscoveryFilterCategory.CAMERA ->
            category == DeviceCategoryDto.SECURITY_CAMERA || 554 in openPorts || hasTag("camera", "rtsp", "onvif")
        DiscoveryFilterCategory.IOT ->
            category == DeviceCategoryDto.IOT_MEDIA || hasTag("iot", "media", "cast", "mdns", "ssdp", "upnp")
        DiscoveryFilterCategory.SSH ->
            22 in openPorts || hasTag("ssh")
        DiscoveryFilterCategory.HTTP ->
            80 in openPorts || 443 in openPorts || 8080 in openPorts || 8443 in openPorts || hasTag("http", "https")
        DiscoveryFilterCategory.SMB ->
            139 in openPorts || 445 in openPorts || hasTag("smb", "cifs", "netbios")
    }

    fun matchesTag(rawTag: String): Boolean {
        val t = rawTag.trim().lowercase(Locale.ROOT)
        if (t.isEmpty()) return true
        return serviceTags.any { t in it.lowercase(Locale.ROOT) } ||
            discoveredBy.any { t in it.name.lowercase(Locale.ROOT) } ||
            (t == "ssh" && 22 in openPorts) ||
            (t == "http" && (80 in openPorts || 443 in openPorts || 8080 in openPorts)) ||
            (t == "smb" && (139 in openPorts || 445 in openPorts)) ||
            (t == "printer" && 9100 in openPorts)
    }

    private fun hasTag(vararg candidates: String): Boolean =
        serviceTags.any { tag ->
            val lower = tag.lowercase(Locale.ROOT)
            candidates.any { it in lower }
        }
}

/** Progress snapshot emitted while scanning a LAN CIDR. */
data class DiscoveryProgressDto(
    val cidr: String,
    val scannedCount: Int,
    val totalCount: Int,
    val hosts: List<DiscoveredHostDto>,
    val isComplete: Boolean,
    val error: String? = null
)

/** Open TCP port result emitted by [PortScannerPort]. */
data class OpenPortDto(
    val port: Int,
    val serviceName: String,
    val banner: String = "",
    val latencyMs: Long = 0L
)

/** Progress snapshot emitted while scanning TCP ports on a single host. */
data class PortScanProgressDto(
    val targetIp: String,
    val scannedCount: Int,
    val totalCount: Int,
    val openPorts: List<OpenPortDto>,
    val isComplete: Boolean,
    val error: String? = null
)

enum class TrustStatus { TRUSTED, WATCHED, UNKNOWN }

data class KnownDeviceDto(
    val key: String, val ip: String, val mac: String? = null, val label: String = "",
    val vendor: String = "", val trust: TrustStatus = TrustStatus.UNKNOWN,
    val watched: Boolean = false, val isOnline: Boolean = true, val lastSeenMs: Long = 0L
)

data class GuardSnapshotDto(
    val devices: List<KnownDeviceDto> = emptyList(), val newDeviceCount: Int = 0,
    val isScheduled: Boolean = false, val scheduleIntervalMinutes: Int = 15,
    val lastScanMs: Long = 0L, val engineState: EngineState = EngineState.Idle
)

data class ServiceRecordDto(
    val protocol: String, val name: String, val ip: String,
    val port: Int? = null, val details: String = ""
)

data class IpGeoDto(
    val query: String, val ip: String, val country: String = "", val city: String = "",
    val isp: String = "", val asn: String = "", val timezone: String = "",
    val lat: Double? = null, val lon: Double? = null
)

data class OuiLookupDto(val mac: String, val prefix: String, val vendor: String, val country: String = "")

data class WolResultDto(
    val mac: String, val broadcastIp: String, val port: Int, val sentAtMs: Long, val summary: String
)

enum class TopologyViewMode(val label: String) { RADIAL_2D("2D Radial"), ORBIT_3D("3D Orbit") }

enum class TopologyNodeStatus(val label: String) {
    TRUSTED("Connu"), WATCHED("Surveillé"), UNKNOWN("Inconnu"), OFFLINE("Hors ligne")
}

data class TopologyNodeDto(
    val host: DiscoveredHostDto, val label: String, val typeLabel: String,
    val category: DeviceCategoryDto, val status: TopologyNodeStatus,
    val isGateway: Boolean, val ringIndex: Int, val angleRad: Float, val zOffset: Float
)

/** Pure-JVM port for LAN host discovery and cache persistence. */
interface LanDiscoveryPort {
    suspend fun detectLocalCidr(): String?
    suspend fun loadCachedHosts(): List<DiscoveredHostDto>
    suspend fun saveHosts(hosts: List<DiscoveredHostDto>)
    suspend fun saveHost(host: DiscoveredHostDto)
    fun discover(cidr: String): Flow<DiscoveryProgressDto>
}

/** Pure-JVM port for TCP port scanning with banner capture. */
interface PortScannerPort {
    fun scan(ip: String, ports: List<Int> = emptyList()): Flow<PortScanProgressDto>
}

/** Pure-JVM port for Network Guard device tracking and scheduling. */
interface NetworkGuardPort {
    val state: StateFlow<GuardSnapshotDto>
    suspend fun refresh(): AppResult<GuardSnapshotDto>
    suspend fun setTrust(key: String, trust: TrustStatus): AppResult<Unit>
    suspend fun setWatched(key: String, watched: Boolean): AppResult<Unit>
    suspend fun renameDevice(key: String, label: String): AppResult<Unit>
    suspend fun setSchedule(enabled: Boolean, intervalMinutes: Int = 15): AppResult<Unit>
}

/** Pure-JVM port for service discovery, lookups, and Wake-on-LAN. */
interface LookupAndWolPort {
    fun discoverUpnpMdns(timeoutMs: Long = 3_000L): Flow<List<ServiceRecordDto>>
    fun discoverNetbiosLlmnr(cidr: String? = null): Flow<List<ServiceRecordDto>>
    suspend fun lookupIpGeo(target: String, userOptIn: Boolean): AppResult<IpGeoDto>
    suspend fun lookupMacOui(mac: String): AppResult<OuiLookupDto>
    suspend fun sendWakeOnLan(
        mac: String,
        broadcastIp: String = "255.255.255.255",
        port: Int = 9
    ): AppResult<WolResultDto>
}

/** Injected dependencies required by F6 ViewModels (zero Context). */
data class DiscoveryDependencies(
    val lanDiscovery: LanDiscoveryPort,
    val portScanner: PortScannerPort,
    val networkGuard: NetworkGuardPort,
    val lookupAndWol: LookupAndWolPort,
    val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    val clockMs: () -> Long = System::currentTimeMillis
)

/** Cross-feature navigation callbacks owned by `:app`. */
data class DiscoveryNavigationCallbacks(
    val onOpenPing: (ip: String) -> Unit = {},
    val onOpenTraceroute: (ip: String) -> Unit = {},
    val onBack: () -> Unit = {}
)

/** Immutable UI state for LAN Discovery + Topology. */
data class DiscoveryUiState(
    val cidr: String = "192.168.1.0/24",
    val isScanning: Boolean = false,
    val scannedCount: Int = 0,
    val totalCount: Int = 0,
    val hosts: List<DiscoveredHostDto> = emptyList(),
    val searchQuery: String = "",
    val selectedCategory: DiscoveryFilterCategory? = null,
    val selectedTag: String? = null,
    val selectedHost: DiscoveredHostDto? = null,
    val topologyMode: TopologyViewMode = TopologyViewMode.ORBIT_3D,
    val topologyNodes: List<TopologyNodeDto> = emptyList(),
    val engineState: EngineState = EngineState.Idle,
    val error: String? = null
) {
    val filteredHosts: List<DiscoveredHostDto>
        get() = hosts.filter { host ->
            host.matchesQuery(searchQuery) &&
                (selectedCategory == null || host.matchesCategory(selectedCategory)) &&
                (selectedTag == null || host.matchesTag(selectedTag))
        }
}

/** Immutable UI state for Network Guard. */
data class GuardUiState(
    val devices: List<KnownDeviceDto> = emptyList(),
    val newDeviceCount: Int = 0,
    val isScheduled: Boolean = false,
    val scheduleIntervalMinutes: Int = 15,
    val lastScanMs: Long = 0L,
    val isRefreshing: Boolean = false,
    val engineState: EngineState = EngineState.Idle,
    val error: String? = null
)

/** Immutable UI state for the 6 discovery tools. */
data class DiscoveryToolsUiState(
    val portScanTarget: String = "",
    val isPortScanning: Boolean = false,
    val portScanScanned: Int = 0,
    val portScanTotal: Int = 0,
    val openPorts: List<OpenPortDto> = emptyList(),
    val portScanComplete: Boolean = false,
    val portScanError: String? = null,
    val isUpnpScanning: Boolean = false,
    val upnpRecords: List<ServiceRecordDto> = emptyList(),
    val upnpError: String? = null,
    val isNetbiosScanning: Boolean = false,
    val netbiosRecords: List<ServiceRecordDto> = emptyList(),
    val netbiosError: String? = null,
    val ipGeoQuery: String = "",
    val ipGeoOptIn: Boolean = false,
    val isIpGeoLoading: Boolean = false,
    val ipGeoResult: IpGeoDto? = null,
    val ipGeoError: String? = null,
    val ouiQuery: String = "",
    val isOuiLoading: Boolean = false,
    val ouiResult: OuiLookupDto? = null,
    val ouiError: String? = null,
    val wolMac: String = "",
    val wolBroadcast: String = "255.255.255.255",
    val wolPort: Int = 9,
    val isWolSending: Boolean = false,
    val wolResult: WolResultDto? = null,
    val wolError: String? = null
) {
    val activeToolCount: Int
        get() = listOf(isPortScanning, isUpnpScanning, isNetbiosScanning, isIpGeoLoading, isOuiLoading, isWolSending).count { it }
}

/** Pure-Kotlin input validators shared by F6 ViewModels. */
object DiscoveryValidators {
    private val MAC_HEX_REGEX = Regex("^[0-9A-Fa-f]{12}$")

    fun isValidIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            val n = part.toIntOrNull()
            n != null && n in 0..255 && part == n.toString()
        }
    }

    fun isValidCidr(cidr: String): Boolean {
        val trimmed = cidr.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash == trimmed.lastIndex) return false
        val ip = trimmed.substring(0, slash)
        val prefix = trimmed.substring(slash + 1).toIntOrNull() ?: return false
        return isValidIpv4(ip) && prefix in 8..32
    }

    fun normalizeMac(raw: String): String? {
        val hex = raw.trim().replace(":", "").replace("-", "").replace(".", "")
        if (!MAC_HEX_REGEX.matches(hex)) return null
        return hex.uppercase(Locale.ROOT).chunked(2).joinToString(":")
    }
}
