package io.pinglynx.feature.sysadmin

import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult

enum class SysadminToolSection(val label: String) {
    DISCOVER("Découvrir"),
    DIAGNOSE("Diagnostiquer"),
    MANAGE("Gérer"),
    SECURITY("Sécurité & Coffre")
}

enum class SysadminToolId {
    PORT_SCANNER, UPNP_MDNS, NETBIOS, SNMP_MIB, IP_GEO, MAC_OUI,
    SMART_DIAGNOSE, SPEEDTEST, PING, TRACEROUTE, DNS_RDAP, SITES_MONITOR, DATA_USAGE,
    SSH_TERMINAL, WOL, WIFI_TRANSFER, AUTOMATIONS, VLSM_POE_RF, WIFI_QR,
    PRIVACY_SHIELD, RF_SECURITY_AUDIT, WIFI_VAULT, ROUTER_GUIDE, PCAP_CAPTURE
}

data class SysadminToolItem(
    val id: SysadminToolId,
    val section: SysadminToolSection,
    val title: String,
    val subtitle: String,
    val badge: String? = null
)

object SysadminToolsCatalog {
    val ITEMS: List<SysadminToolItem> = listOf(
        // 1. Découvrir
        SysadminToolItem(SysadminToolId.PORT_SCANNER, SysadminToolSection.DISCOVER, "Port Scanner", "TCP 3-états OPEN/CLOSED/FILTERED"),
        SysadminToolItem(SysadminToolId.UPNP_MDNS, SysadminToolSection.DISCOVER, "UPnP / mDNS", "Découverte Bonjour, SSDP & UBNT"),
        SysadminToolItem(SysadminToolId.NETBIOS, SysadminToolSection.DISCOVER, "NetBIOS / LLMNR", "Noms d'hôtes LAN & IPv6 EUI-64"),
        SysadminToolItem(SysadminToolId.SNMP_MIB, SysadminToolSection.DISCOVER, "SNMP & MIB", "v1/v2c/v3 GET/WALK & MIB-II/dot11", "PRO"),
        SysadminToolItem(SysadminToolId.IP_GEO, SysadminToolSection.DISCOVER, "IP Geolocation", "ASN, FAI & pays (opt-in HTTPS)"),
        SysadminToolItem(SysadminToolId.MAC_OUI, SysadminToolSection.DISCOVER, "MAC / OUI", "Base constructeurs 100% offline"),
        // 2. Diagnostiquer
        SysadminToolItem(SysadminToolId.SMART_DIAGNOSE, SysadminToolSection.DIAGNOSE, "Smart Diagnose", "Diagnostic 4 étapes & notes A–F", "AI"),
        SysadminToolItem(SysadminToolId.SPEEDTEST, SysadminToolSection.DIAGNOSE, "Speedtest WAN/LAN", "Débit Internet & iperf3 local"),
        SysadminToolItem(SysadminToolId.PING, SysadminToolSection.DIAGNOSE, "Ping", "Latence, gigue & perte de paquets"),
        SysadminToolItem(SysadminToolId.TRACEROUTE, SysadminToolSection.DIAGNOSE, "Traceroute", "Sauts TTL, IP & RTT par hop"),
        SysadminToolItem(SysadminToolId.DNS_RDAP, SysadminToolSection.DIAGNOSE, "DNS & RDAP", "A/AAAA/PTR & WHOIS HTTPS"),
        SysadminToolItem(SysadminToolId.SITES_MONITOR, SysadminToolSection.DIAGNOSE, "Sites Monitor", "HTTP(S)/TCP uptime & alertes", "NEW"),
        SysadminToolItem(SysadminToolId.DATA_USAGE, SysadminToolSection.DIAGNOSE, "Conso Data", "Rx/Tx Wi-Fi & Mobile par app", "NEW"),
        // 3. Gérer
        SysadminToolItem(SysadminToolId.SSH_TERMINAL, SysadminToolSection.MANAGE, "Terminal SSH/Telnet", "JSch BSD, pin SHA-256 & Keystore", "PRO"),
        SysadminToolItem(SysadminToolId.WOL, SysadminToolSection.MANAGE, "Wake-on-LAN", "Paquet magique UDP broadcast"),
        SysadminToolItem(SysadminToolId.WIFI_TRANSFER, SysadminToolSection.MANAGE, "Transfert Wi-Fi", "HTTP LAN, IP Wi-Fi & PIN 6 chiffres", "PIN"),
        SysadminToolItem(SysadminToolId.AUTOMATIONS, SysadminToolSection.MANAGE, "Automations", "Deep Scan, Ping Watch & Auto-Export", "NEW"),
        SysadminToolItem(SysadminToolId.VLSM_POE_RF, SysadminToolSection.MANAGE, "VLSM / PoE / RF", "Sous-réseaux IPv4/v6, PoE & Fresnel"),
        SysadminToolItem(SysadminToolId.WIFI_QR, SysadminToolSection.MANAGE, "Wi-Fi QR", "Générateur offline & scan CameraX"),
        // 4. Sécurité & Coffre
        SysadminToolItem(SysadminToolId.PRIVACY_SHIELD, SysadminToolSection.SECURITY, "Privacy Shield", "Trackers BLE, caméras IR & EMF"),
        SysadminToolItem(SysadminToolId.RF_SECURITY_AUDIT, SysadminToolSection.SECURITY, "Audit Sécurité RF", "Rogue AP, Evil Twin, WPA/WPS/PMF"),
        SysadminToolItem(SysadminToolId.WIFI_VAULT, SysadminToolSection.SECURITY, "Coffre Wi-Fi PIN", "AES-256-GCM Keystore & générateur", "AES"),
        SysadminToolItem(SysadminToolId.ROUTER_GUIDE, SysadminToolSection.SECURITY, "Guide Routeurs", "55+ identifiants BE/EU/Pro offline", "55+"),
        SysadminToolItem(SysadminToolId.PCAP_CAPTURE, SysadminToolSection.SECURITY, "Capture PCAP", "Pont Intent vers PCAPdroid (SAF)")
    )
}

enum class SshAuthMode { PASSWORD, KEY }
enum class SshSessionState { DISCONNECTED, CONNECTING, AWAITING_HOST_KEY, CONNECTED, ERROR }

data class SshHostKeyChallenge(
    val host: String,
    val port: Int,
    val fingerprintSha256: String,
    val isMismatch: Boolean
)

data class SshConnectionRequest(
    val host: String,
    val port: Int = 22,
    val username: String,
    val secret: String = "",
    val authMode: SshAuthMode = SshAuthMode.PASSWORD,
    val acceptUnknownKey: Boolean = false
)

data class SshTerminalLine(
    val id: Long,
    val text: String,
    val isError: Boolean = false,
    val timestampMs: Long = 0L
)

enum class SnmpVersion { V1, V2C, V3 }

data class SnmpRequest(
    val host: String,
    val port: Int = 161,
    val version: SnmpVersion = SnmpVersion.V2C,
    val community: String = "public",
    val oid: String,
    val v3User: String = "",
    val timeoutMs: Long = 3_000L
)

data class SnmpVarBind(
    val oid: String,
    val symbol: String = "",
    val value: String,
    val type: String = "STRING"
)

enum class LanTransferState { STOPPED, RUNNING, LOCKED_OUT, ERROR }

data class LanTransferInfo(
    val state: LanTransferState = LanTransferState.STOPPED,
    val bindAddress: String = "",
    val port: Int = 0,
    val pin: String = "",
    val sharedPath: String = "",
    val activeClients: Int = 0,
    val failedAttempts: Int = 0,
    val maxBytes: Long = 100L * 1024L * 1024L,
    val errorMessage: String? = null
)

enum class VaultState { UNINITIALIZED, LOCKED, UNLOCKED }

data class VaultEntry(
    val id: String,
    val ssid: String,
    val bssid: String = "",
    val security: String = "WPA2",
    val notes: String = "",
    val updatedAtMs: Long = 0L
)

enum class SysadminCalcTab(val label: String) {
    VLSM("VLSM/IP"),
    POE("Budget PoE"),
    RF("RF/dBm")
}

data class VlsmResult(
    val network: String,
    val broadcast: String,
    val firstHost: String,
    val lastHost: String,
    val mask: String,
    val usableHosts: Long,
    val prefix: Int
)

data class PoeResult(
    val standard: String,
    val budgetWatts: Double,
    val usedWatts: Double,
    val remainingWatts: Double,
    val utilizationPct: Double,
    val overloaded: Boolean
)

data class RfCalcResult(
    val distanceMeters: Double,
    val frequencyMhz: Double,
    val fsplDb: Double,
    val fresnelZone1Meters: Double
)

enum class WifiQrSecurity { WPA, WEP, NOPASS }

data class WifiQrPayload(
    val ssid: String,
    val password: String = "",
    val security: WifiQrSecurity = WifiQrSecurity.WPA,
    val hidden: Boolean = false
)

data class RouterBrandEntry(
    val brand: String,
    val model: String,
    val defaultIp: String,
    val defaultUser: String,
    val defaultPass: String,
    val category: String = "EU",
    val notes: String = ""
)

data class PcapStatus(
    val installed: Boolean,
    val packageName: String = "com.emanuelef.remote_capture",
    val versionName: String? = null
)

interface SshPort {
    suspend fun connect(request: SshConnectionRequest): AppResult<SshHostKeyChallenge?>
    suspend fun respondHostKey(host: String, port: Int, fingerprintSha256: String, accepted: Boolean): AppResult<Unit>
    suspend fun sendCommand(command: String): AppResult<List<String>>
    suspend fun disconnect(): AppResult<Unit>
}

interface SnmpPort {
    suspend fun get(request: SnmpRequest): AppResult<SnmpVarBind>
    suspend fun walk(request: SnmpRequest): AppResult<List<SnmpVarBind>>
    fun resolveMib(oid: String): String
}

interface LanTransferPort {
    suspend fun start(sharedPath: String, port: Int = 8080): AppResult<LanTransferInfo>
    suspend fun stop(): AppResult<LanTransferInfo>
    suspend fun rotatePin(): AppResult<LanTransferInfo>
    suspend fun recordFailedAttempt(): AppResult<LanTransferInfo>
}

interface VaultPort {
    suspend fun isInitialized(): AppResult<Boolean>
    suspend fun setupPin(pin: String): AppResult<Unit>
    suspend fun unlock(pin: String): AppResult<Boolean>
    suspend fun lock()
    suspend fun listEntries(): AppResult<List<VaultEntry>>
    suspend fun upsertEntry(entry: VaultEntry, secret: String?): AppResult<Unit>
    suspend fun deleteEntry(id: String): AppResult<Unit>
    suspend fun revealSecret(id: String): AppResult<String?>
}

interface CalculatorPort {
    fun computeVlsm(cidr: String): AppResult<VlsmResult>
    fun computePoe(standard: String, budgetWatts: Double, loadsWatts: List<Double>): AppResult<PoeResult>
    fun computeRf(distanceMeters: Double, frequencyMhz: Double): AppResult<RfCalcResult>
}

interface WifiQrPort {
    fun encode(payload: WifiQrPayload): AppResult<String>
    fun parse(raw: String): AppResult<WifiQrPayload>
    fun redact(payload: WifiQrPayload): String
}

interface RouterGuidePort {
    fun search(query: String): List<RouterBrandEntry>
}

interface PcapBridgePort {
    fun availability(): PcapStatus
    suspend fun launchCapture(targetFilter: String = ""): AppResult<Unit>
}

data class SysadminDependencies(
    val sshPort: SshPort,
    val snmpPort: SnmpPort,
    val lanTransferPort: LanTransferPort,
    val vaultPort: VaultPort,
    val calculatorPort: CalculatorPort,
    val wifiQrPort: WifiQrPort,
    val routerGuidePort: RouterGuidePort,
    val pcapBridgePort: PcapBridgePort,
    val dispatchers: DispatcherProvider,
    val clockMs: () -> Long = System::currentTimeMillis,
    val vaultLockTimeoutSec: Long = 120L,
    val sshBufferLimit: Int = 500
)

data class SysadminNavigationCallbacks(
    val onOpenTool: (SysadminToolId, String) -> Unit = { _, _ -> },
    val onOpenWol: (String) -> Unit = {},
    val onBack: () -> Unit = {}
)

data class SysadminSessionUiState(
    val engineState: EngineState = EngineState.Idle,
    val sshState: SshSessionState = SshSessionState.DISCONNECTED,
    val sshHost: String = "",
    val sshPort: Int = 22,
    val sshUsername: String = "",
    val sshChallenge: SshHostKeyChallenge? = null,
    val sshBuffer: List<SshTerminalLine> = emptyList(),
    val sshError: String? = null,
    val snmpLoading: Boolean = false,
    val snmpResults: List<SnmpVarBind> = emptyList(),
    val snmpError: String? = null,
    val lanTransfer: LanTransferInfo = LanTransferInfo(),
    val vaultState: VaultState = VaultState.UNINITIALIZED,
    val vaultEntries: List<VaultEntry> = emptyList(),
    val revealedSecret: String? = null,
    val lastVaultActivityMs: Long = 0L,
    val vaultError: String? = null,
    val message: String? = null
)

data class SysadminUtilitiesUiState(
    val engineState: EngineState = EngineState.Idle,
    val toolQuery: String = "",
    val selectedSection: SysadminToolSection? = null,
    val allTools: List<SysadminToolItem> = SysadminToolsCatalog.ITEMS,
    val filteredTools: List<SysadminToolItem> = SysadminToolsCatalog.ITEMS,
    val calcTab: SysadminCalcTab = SysadminCalcTab.VLSM,
    val vlsmResult: VlsmResult? = null,
    val poeResult: PoeResult? = null,
    val rfResult: RfCalcResult? = null,
    val calcError: String? = null,
    val qrPayload: WifiQrPayload? = null,
    val qrEncodedText: String? = null,
    val qrRedactedPreview: String? = null,
    val qrMatrix: List<BooleanArray> = emptyList(),
    val qrError: String? = null,
    val routerQuery: String = "",
    val routerEntries: List<RouterBrandEntry> = emptyList(),
    val pcapStatus: PcapStatus = PcapStatus(installed = false),
    val pcapLaunched: Boolean = false,
    val message: String? = null
)
