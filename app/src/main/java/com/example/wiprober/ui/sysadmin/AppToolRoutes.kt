package com.example.wiprober.ui.sysadmin

import io.pinglynx.feature.sysadmin.SysadminToolId

/**
 * Typed `:app`-level route union decoupling the 24-tool F8 hub from all other feature modules.
 */
sealed interface ToolRoute {
    data class PortScanner(val initialHost: String = "") : ToolRoute
    data object UpnpMdns : ToolRoute
    data object NetbiosLlmnr : ToolRoute
    data class SnmpMib(val initialHost: String = "") : ToolRoute
    data class IpGeo(val initialQuery: String = "") : ToolRoute
    data class MacOui(val initialMac: String = "") : ToolRoute
    data object SmartDiagnose : ToolRoute
    data object Speedtest : ToolRoute
    data class Ping(val initialHost: String = "") : ToolRoute
    data class Traceroute(val initialHost: String = "") : ToolRoute
    data class DnsRdap(val initialQuery: String = "") : ToolRoute
    data object SitesMonitor : ToolRoute
    data object DataUsage : ToolRoute
    data class SshTerminal(val initialHost: String = "") : ToolRoute
    data class Wol(val initialMac: String = "") : ToolRoute
    data object WifiTransfer : ToolRoute
    data object Automations : ToolRoute
    data object VlsmPoeRf : ToolRoute
    data object WifiQr : ToolRoute
    data object PrivacyShield : ToolRoute
    data object RfSecurityAudit : ToolRoute
    data object WifiVault : ToolRoute
    data object RouterGuide : ToolRoute
    data object PcapCapture : ToolRoute
}

/** Compile-time exhaustive mapping from F8 [SysadminToolId] to `:app` [ToolRoute]. */
fun SysadminToolId.toToolRoute(defaultHost: String = ""): ToolRoute = when (this) {
    SysadminToolId.PORT_SCANNER -> ToolRoute.PortScanner(defaultHost)
    SysadminToolId.UPNP_MDNS -> ToolRoute.UpnpMdns
    SysadminToolId.NETBIOS -> ToolRoute.NetbiosLlmnr
    SysadminToolId.SNMP_MIB -> ToolRoute.SnmpMib(defaultHost)
    SysadminToolId.IP_GEO -> ToolRoute.IpGeo()
    SysadminToolId.MAC_OUI -> ToolRoute.MacOui()
    SysadminToolId.SMART_DIAGNOSE -> ToolRoute.SmartDiagnose
    SysadminToolId.SPEEDTEST -> ToolRoute.Speedtest
    SysadminToolId.PING -> ToolRoute.Ping(defaultHost)
    SysadminToolId.TRACEROUTE -> ToolRoute.Traceroute(defaultHost)
    SysadminToolId.DNS_RDAP -> ToolRoute.DnsRdap()
    SysadminToolId.SITES_MONITOR -> ToolRoute.SitesMonitor
    SysadminToolId.DATA_USAGE -> ToolRoute.DataUsage
    SysadminToolId.SSH_TERMINAL -> ToolRoute.SshTerminal(defaultHost)
    SysadminToolId.WOL -> ToolRoute.Wol()
    SysadminToolId.WIFI_TRANSFER -> ToolRoute.WifiTransfer
    SysadminToolId.AUTOMATIONS -> ToolRoute.Automations
    SysadminToolId.VLSM_POE_RF -> ToolRoute.VlsmPoeRf
    SysadminToolId.WIFI_QR -> ToolRoute.WifiQr
    SysadminToolId.PRIVACY_SHIELD -> ToolRoute.PrivacyShield
    SysadminToolId.RF_SECURITY_AUDIT -> ToolRoute.RfSecurityAudit
    SysadminToolId.WIFI_VAULT -> ToolRoute.WifiVault
    SysadminToolId.ROUTER_GUIDE -> ToolRoute.RouterGuide
    SysadminToolId.PCAP_CAPTURE -> ToolRoute.PcapCapture
}
