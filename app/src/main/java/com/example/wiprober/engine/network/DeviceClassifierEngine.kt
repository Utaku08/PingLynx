package com.example.wiprober.engine.network

/** Broad functional family for classified LAN devices. */
enum class DeviceCategory {
    NETWORK_INFRA,
    COMPUTE_SERVER,
    PERSONAL_MOBILE,
    MEDIA_GAMING,
    SMART_HOME_IOT,
    SECURITY_BUILDING,
    INDUSTRIAL_POWER,
    OFFICE_COMMS,
    UNKNOWN
}

/** 44 concrete device types plus [UNKNOWN] (45 entries total). */
enum class DeviceType(val label: String, val category: DeviceCategory) {
    ROUTER("Router / Gateway", DeviceCategory.NETWORK_INFRA),
    SWITCH("Managed Switch", DeviceCategory.NETWORK_INFRA),
    ACCESS_POINT("Access Point", DeviceCategory.NETWORK_INFRA),
    FIREWALL("Firewall / UTM", DeviceCategory.NETWORK_INFRA),
    MODEM_ONT("Modem / ONT", DeviceCategory.NETWORK_INFRA),
    MESH_NODE("Mesh Wi-Fi Node", DeviceCategory.NETWORK_INFRA),

    NAS("NAS Storage", DeviceCategory.COMPUTE_SERVER),
    SERVER("Server", DeviceCategory.COMPUTE_SERVER),
    HYPERVISOR("Hypervisor", DeviceCategory.COMPUTE_SERVER),
    SINGLE_BOARD_COMPUTER("Single-Board Computer", DeviceCategory.COMPUTE_SERVER),

    WINDOWS_PC("Windows PC", DeviceCategory.PERSONAL_MOBILE),
    MAC_COMPUTER("Mac Computer", DeviceCategory.PERSONAL_MOBILE),
    LINUX_WORKSTATION("Linux Workstation", DeviceCategory.PERSONAL_MOBILE),
    CHROMEBOOK("Chromebook", DeviceCategory.PERSONAL_MOBILE),

    SMARTPHONE_IOS("iPhone", DeviceCategory.PERSONAL_MOBILE),
    SMARTPHONE_ANDROID("Android Phone", DeviceCategory.PERSONAL_MOBILE),
    TABLET("Tablet", DeviceCategory.PERSONAL_MOBILE),
    WEARABLE("Wearable", DeviceCategory.PERSONAL_MOBILE),

    SMART_TV("Smart TV", DeviceCategory.MEDIA_GAMING),
    STREAMING_BOX("Streaming Box", DeviceCategory.MEDIA_GAMING),
    GAME_CONSOLE("Game Console", DeviceCategory.MEDIA_GAMING),
    SMART_SPEAKER("Smart Speaker", DeviceCategory.MEDIA_GAMING),
    MEDIA_RECEIVER("AV Receiver", DeviceCategory.MEDIA_GAMING),

    IP_CAMERA("IP Camera", DeviceCategory.SECURITY_BUILDING),
    NVR_DVR("NVR / DVR", DeviceCategory.SECURITY_BUILDING),
    SMART_DOORBELL("Smart Doorbell", DeviceCategory.SECURITY_BUILDING),

    PRINTER("Printer", DeviceCategory.OFFICE_COMMS),
    SCANNER("Scanner", DeviceCategory.OFFICE_COMMS),
    VOIP_PHONE("VoIP Phone", DeviceCategory.OFFICE_COMMS),
    CONFERENCE_SYSTEM("Conference System", DeviceCategory.OFFICE_COMMS),

    SMART_THERMOSTAT("Smart Thermostat", DeviceCategory.SMART_HOME_IOT),
    SMART_PLUG("Smart Plug", DeviceCategory.SMART_HOME_IOT),
    SMART_LIGHT("Smart Light", DeviceCategory.SMART_HOME_IOT),
    ROBOT_VACUUM("Robot Vacuum", DeviceCategory.SMART_HOME_IOT),
    SMART_HUB("Smart Home Hub", DeviceCategory.SMART_HOME_IOT),
    SMART_LOCK("Smart Lock", DeviceCategory.SMART_HOME_IOT),
    SMART_APPLIANCE("Smart Appliance", DeviceCategory.SMART_HOME_IOT),
    WEATHER_SENSOR("Weather Sensor", DeviceCategory.SMART_HOME_IOT),

    UPS_PDU("UPS / PDU", DeviceCategory.INDUSTRIAL_POWER),
    SOLAR_INVERTER("Solar Inverter", DeviceCategory.INDUSTRIAL_POWER),
    EV_CHARGER("EV Charger", DeviceCategory.INDUSTRIAL_POWER),
    INDUSTRIAL_PLC("Industrial PLC", DeviceCategory.INDUSTRIAL_POWER),
    POS_TERMINAL("POS Terminal", DeviceCategory.INDUSTRIAL_POWER),
    MEDICAL_OR_LAB("Medical / Lab Device", DeviceCategory.INDUSTRIAL_POWER),

    UNKNOWN("Unknown Device", DeviceCategory.UNKNOWN)
}

/** Evidence channel contributing to a [DeviceClassificationResult]. */
enum class EvidenceSource {
    OUI,
    OPEN_PORT,
    SSH_BANNER,
    HTTP_BANNER,
    MDNS,
    UPNP,
    SNMP_SYSDESCR,
    NETBIOS,
    HOSTNAME,
    UBNT_DISCOVERY
}

/** Individual weighted clue explaining why a device matched a [DeviceType]. */
data class EvidenceTag(
    val source: EvidenceSource,
    val detail: String,
    val weight: Int
)

/** Normalized multi-protocol evidence bag fed into [DeviceClassifierEngine]. */
data class DeviceClassificationInput(
    val ip: String = "",
    val mac: String? = null,
    val vendor: String = "",
    val hostname: String = "",
    val openPorts: Set<Int> = emptySet(),
    val banners: Map<Int, String> = emptyMap(),
    val mdnsServices: Set<String> = emptySet(),
    val upnpInfo: Set<String> = emptySet(),
    val snmpSysDescr: String = "",
    val snmpSysName: String = "",
    val netbiosName: String = "",
    val serviceTags: Set<String> = emptySet()
) {
    companion object {
        fun fromDiscoveredHost(host: DiscoveredLanHost): DeviceClassificationInput {
            val mdns = LinkedHashSet<String>()
            val upnp = LinkedHashSet<String>()
            for (raw in host.serviceTags) {
                val lower = raw.lowercase()
                when {
                    lower.startsWith("_") || lower.contains("._tcp") || lower.contains("._udp") || lower == "mdns" ->
                        mdns.add(raw)
                    lower.contains("upnp") || lower.contains("ssdp") || lower.contains("dlna") ||
                        lower.contains("internetgateway") || lower.contains("mediarenderer") ->
                        upnp.add(raw)
                }
            }
            return DeviceClassificationInput(
                ip = host.ip,
                mac = host.mac,
                vendor = host.vendor,
                hostname = host.hostname,
                openPorts = host.openPorts,
                banners = host.banners,
                mdnsServices = mdns,
                upnpInfo = upnp,
                snmpSysDescr = host.snmpSysDescr,
                snmpSysName = host.snmpSysName,
                netbiosName = if ("NetBIOS" in host.serviceTags) host.hostname else "",
                serviceTags = host.serviceTags
            )
        }
    }
}

/** Final confidence-calibrated classification result with audit trail. */
data class DeviceClassificationResult(
    val primaryType: DeviceType,
    val category: DeviceCategory,
    val confidencePercent: Int,
    val evidenceTags: List<EvidenceTag>,
    val secondaryCandidates: List<Pair<DeviceType, Int>>,
    val osHint: String
)

/**
 * Pure JVM multi-evidence LAN device classifier combining OUI, open ports, SSH/HTTP/RTSP banners,
 * mDNS/UPnP records, SNMP `sysDescr`, NetBIOS, hostname, and Ubiquiti discovery signals into
 * 44 concrete device types (+ [DeviceType.UNKNOWN]).
 */
object DeviceClassifierEngine {
    private data class MatchRule(
        val type: DeviceType,
        val keywords: Array<String>,
        val weight: Int,
        val label: String,
        val osHint: String = ""
    )

    private data class PortRule(
        val ports: IntArray,
        val type: DeviceType,
        val weight: Int,
        val label: String,
        val osHint: String = ""
    )

    private const val MAX_TEXT_LEN = 256
    private const val MAX_TAGS = 16

    private val SNMP_RULES = arrayOf(
        MatchRule(DeviceType.ACCESS_POINT, arrayOf("uap", "unifi ap", "aironet", "aruba ap", "iap-", "eap", "capwap", "ruckus"), 60, "SNMP AP", "Embedded Wi-Fi OS"),
        MatchRule(DeviceType.SWITCH, arrayOf("usw", "catalyst", "procurve", "powerconnect", "edgeswitch", "swos", "aruba switch", "gs108", "sg300", "nexus", "nx-os"), 60, "SNMP Switch", "Switch OS"),
        MatchRule(DeviceType.FIREWALL, arrayOf("fortigate", "fortios", "pfsense", "opnsense", "sophos", "sonicwall", "palo alto", "pan-os", "watchguard", "meraki mx", "udm"), 62, "SNMP Firewall", "Firewall OS"),
        MatchRule(DeviceType.ROUTER, arrayOf("routeros", "mikrotik", "edgeos", "edgerouter", "cisco ios", "junos", "openwrt", "fritz!os", "zywall", "router", "vyos"), 58, "SNMP Router", "Router OS"),
        MatchRule(DeviceType.NAS, arrayOf("synology", "diskstation", "qnap", "qts", "truenas", "freenas", "asustor", "terramaster", "readynas"), 60, "SNMP NAS", "NAS OS"),
        MatchRule(DeviceType.HYPERVISOR, arrayOf("vmware esxi", "esxi", "proxmox", "xcp-ng", "xenserver", "hyper-v"), 60, "SNMP Hypervisor", "Hypervisor"),
        MatchRule(DeviceType.UPS_PDU, arrayOf("apc web/snmp", "smart-ups", "eaton", "cyberpower", "tripp lite", "vertiv", "liebert", "raritan", "pdu", "ups"), 62, "SNMP UPS/PDU", "UPS Firmware"),
        MatchRule(DeviceType.PRINTER, arrayOf("jetdirect", "laserjet", "officejet", "brother", "canon", "epson", "xerox", "ricoh", "kyocera", "lexmark", "konica", "printer", "mfp"), 58, "SNMP Printer", "Printer Firmware"),
        MatchRule(DeviceType.IP_CAMERA, arrayOf("hikvision", "dahua", "axis", "reolink", "hanwha", "vivotek", "bosch camera", "ipcam", "ip camera"), 58, "SNMP Camera", "Embedded Linux"),
        MatchRule(DeviceType.NVR_DVR, arrayOf("nvr", "dvr", "network video recorder"), 56, "SNMP NVR", "Embedded Linux"),
        MatchRule(DeviceType.VOIP_PHONE, arrayOf("yealink", "polycom", "grandstream", "snom", "cisco ip phone", "avaya", "fanvil", "sip"), 58, "SNMP VoIP", "VoIP OS"),
        MatchRule(DeviceType.INDUSTRIAL_PLC, arrayOf("siemens", "simatic", "s7-", "allen-bradley", "modbus", "schneider", "beckhoff", "wago", "plc"), 64, "SNMP PLC", "RTOS"),
        MatchRule(DeviceType.SOLAR_INVERTER, arrayOf("fronius", "sma", "solaredge", "enphase", "huawei inverter", "growatt", "victron"), 58, "SNMP Inverter", "Embedded OS"),
        MatchRule(DeviceType.WINDOWS_PC, arrayOf("windows"), 42, "SNMP Windows", "Windows"),
        MatchRule(DeviceType.MAC_COMPUTER, arrayOf("darwin", "macos", "mac os x"), 46, "SNMP macOS", "macOS"),
        MatchRule(DeviceType.LINUX_WORKSTATION, arrayOf("linux"), 24, "SNMP Linux", "Linux"),
        MatchRule(DeviceType.SERVER, arrayOf("ubuntu", "debian", "red hat", "centos", "rocky", "almalinux", "freebsd", "idrac", "ilo"), 45, "SNMP Server", "Linux/BSD")
    )

    private val BANNER_RULES = arrayOf(
        MatchRule(DeviceType.ROUTER, arrayOf("routeros", "mikrotik", "openwrt", "luci", "dropbear", "fritz!box", "asuswrt", "edgeos", "dd-wrt", "netgear", "tp-link"), 48, "Banner Router", "Embedded Router OS"),
        MatchRule(DeviceType.FIREWALL, arrayOf("fortigate", "pfsense", "opnsense", "sophos", "sonicwall", "pan-os", "watchguard"), 55, "Banner Firewall", "Firewall OS"),
        MatchRule(DeviceType.ACCESS_POINT, arrayOf("unifi", "uap-", "aruba", "ruckus", "omada", "meraki", "aironet"), 46, "Banner AP", "Embedded Wi-Fi OS"),
        MatchRule(DeviceType.SWITCH, arrayOf("edgeswitch", "catalyst", "procurve", "swos", "usw-", "managed switch"), 48, "Banner Switch", "Switch OS"),
        MatchRule(DeviceType.MODEM_ONT, arrayOf("modem", "docsis", "gpon", "ont", "arris", "technicolor", "sagemcom", "bbox", "livebox", "freebox"), 46, "Banner Modem/ONT", "ISP Firmware"),
        MatchRule(DeviceType.NAS, arrayOf("synology", "diskstation", "dsm", "qnap", "qts", "truenas", "freenas", "openmediavault", "unraid"), 55, "Banner NAS", "NAS OS"),
        MatchRule(DeviceType.HYPERVISOR, arrayOf("proxmox", "pve", "esxi", "vmware", "xcp-ng"), 56, "Banner Hypervisor", "Hypervisor"),
        MatchRule(DeviceType.SMART_HUB, arrayOf("home assistant", "homeassistant", "pi-hole", "pihole", "openhab", "domoticz", "jeedom", "zigbee2mqtt", "octoprint"), 50, "Banner Hub", "Linux"),
        MatchRule(DeviceType.SMART_PLUG, arrayOf("shelly", "tasmota", "esphome", "kasa", "tapo"), 46, "Banner Smart Plug", "RTOS/ESP"),
        MatchRule(DeviceType.IP_CAMERA, arrayOf("hikvision", "dahua", "reolink", "axis", "rtsp/1.", "ipcam", "amcrest", "foscam", "vivotek", "goahead", "boa/"), 50, "Banner Camera", "Embedded Linux"),
        MatchRule(DeviceType.NVR_DVR, arrayOf("nvr", "dvr", "blue iris", "frigate", "zoneminder", "shinobi"), 52, "Banner NVR", "Linux"),
        MatchRule(DeviceType.PRINTER, arrayOf("cups", "jetdirect", "hp ews", "brother", "laserjet", "epson", "canon", "xerox", "ricoh", "kyocera", "ipp"), 50, "Banner Printer", "Printer Firmware"),
        MatchRule(DeviceType.SMART_SPEAKER, arrayOf("sonos", "airplay", "cast", "spotify"), 42, "Banner Speaker", "Embedded Audio"),
        MatchRule(DeviceType.STREAMING_BOX, arrayOf("roku", "plex", "kodi", "jellyfin", "firetv", "appletv"), 46, "Banner Streaming", "Media OS"),
        MatchRule(DeviceType.UPS_PDU, arrayOf("apc", "nut", "smart-ups", "eaton", "cyberpower", "pdu"), 52, "Banner UPS", "UPS Firmware"),
        MatchRule(DeviceType.INDUSTRIAL_PLC, arrayOf("siemens", "simatic", "modbus", "opc ua", "bacnet", "codesys"), 56, "Banner PLC", "RTOS"),
        MatchRule(DeviceType.WINDOWS_PC, arrayOf("for_windows", "microsoft-iis", "win32", "windows"), 46, "Banner Windows", "Windows"),
        MatchRule(DeviceType.SINGLE_BOARD_COMPUTER, arrayOf("raspbian", "raspberry", "armbian", "orangepi"), 46, "Banner SBC", "Linux ARM"),
        MatchRule(DeviceType.LINUX_WORKSTATION, arrayOf("ubuntu", "debian", "fedora", "arch", "openssh"), 26, "Banner Linux/SSH", "Linux"),
        MatchRule(DeviceType.SERVER, arrayOf("nginx", "apache", "caddy", "lighttpd", "freebsd", "redhat", "centos"), 22, "Banner HTTP Server", "Unix/Linux")
    )

    private val MDNS_UPNP_RULES = arrayOf(
        MatchRule(DeviceType.PRINTER, arrayOf("_ipp", "_ipps", "_printer", "_pdl-datastream"), 52, "mDNS Printer"),
        MatchRule(DeviceType.SCANNER, arrayOf("_scanner", "_uscan", "_uscans"), 52, "mDNS Scanner"),
        MatchRule(DeviceType.SMART_TV, arrayOf("mediarenderer", "samsung-tv", "lgwebos", "bravia", "vizio", "dial"), 44, "UPnP/mDNS TV"),
        MatchRule(DeviceType.STREAMING_BOX, arrayOf("_googlecast", "_androidtvremote", "_airplay", "_roku"), 40, "mDNS Streaming"),
        MatchRule(DeviceType.SMART_SPEAKER, arrayOf("_sonos", "_spotify-connect", "_raop", "_googlezone"), 44, "mDNS Audio"),
        MatchRule(DeviceType.SMART_HUB, arrayOf("_hap", "_homekit", "_matter", "_home-assistant", "hue", "wemo"), 44, "mDNS Smart Home"),
        MatchRule(DeviceType.SMART_PLUG, arrayOf("_esphomelib", "_shelly"), 44, "mDNS IoT Plug"),
        MatchRule(DeviceType.IP_CAMERA, arrayOf("_axis-video", "_rtsp", "_onvif"), 50, "mDNS/ONVIF Cam"),
        MatchRule(DeviceType.MAC_COMPUTER, arrayOf("_afpovertcp", "_companion-link", "_workstation"), 34, "mDNS Mac"),
        MatchRule(DeviceType.SMARTPHONE_IOS, arrayOf("_apple-mobdev2", "_apple-pairable"), 52, "mDNS iOS", "iOS"),
        MatchRule(DeviceType.NAS, arrayOf("_adisk", "_smb", "_nfs", "_timecapsule"), 30, "mDNS File Share"),
        MatchRule(DeviceType.ROUTER, arrayOf("internetgatewaydevice", "wanipconnection", "wanpppconnection"), 52, "UPnP IGD Router")
    )

    private val PORT_RULES = arrayOf(
        PortRule(intArrayOf(502, 102, 44818, 47808, 20000, 4840), DeviceType.INDUSTRIAL_PLC, 46, "Industrial Port"),
        PortRule(intArrayOf(104, 11112, 2575), DeviceType.MEDICAL_OR_LAB, 48, "DICOM/HL7 Port"),
        PortRule(intArrayOf(554, 8554, 37777, 3702, 34567, 8899), DeviceType.IP_CAMERA, 38, "Camera/RTSP/ONVIF Port"),
        PortRule(intArrayOf(9100, 631, 515), DeviceType.PRINTER, 42, "Print Port"),
        PortRule(intArrayOf(5060, 5061), DeviceType.VOIP_PHONE, 38, "SIP Port"),
        PortRule(intArrayOf(5000, 5001, 548, 2049, 3260), DeviceType.NAS, 34, "NAS/Storage Port"),
        PortRule(intArrayOf(8006, 902), DeviceType.HYPERVISOR, 46, "Hypervisor Port"),
        PortRule(intArrayOf(3389, 135, 5985, 5986), DeviceType.WINDOWS_PC, 34, "Windows Port", "Windows"),
        PortRule(intArrayOf(62078), DeviceType.SMARTPHONE_IOS, 48, "Apple Lockdown 62078", "iOS"),
        PortRule(intArrayOf(8008, 8009, 8060, 55000), DeviceType.STREAMING_BOX, 32, "Cast/Roku Port"),
        PortRule(intArrayOf(8123, 1883, 8883), DeviceType.SMART_HUB, 36, "Smart Hub/MQTT Port"),
        PortRule(intArrayOf(6668, 9999, 55443), DeviceType.SMART_PLUG, 32, "IoT Control Port"),
        PortRule(intArrayOf(3493, 3551), DeviceType.UPS_PDU, 44, "UPS NUT/APC Port"),
        PortRule(intArrayOf(10001), DeviceType.ACCESS_POINT, 32, "UBNT Discovery 10001"),
        PortRule(intArrayOf(53, 179), DeviceType.ROUTER, 26, "DNS/BGP Port"),
        PortRule(intArrayOf(161), DeviceType.SWITCH, 16, "SNMP 161"),
        PortRule(intArrayOf(22), DeviceType.SERVER, 10, "SSH 22"),
        PortRule(intArrayOf(445, 139), DeviceType.WINDOWS_PC, 14, "SMB/NetBIOS Port")
    )

    private val OUI_RULES = arrayOf(
        MatchRule(DeviceType.ACCESS_POINT, arrayOf("ubiquiti", "aruba", "ruckus", "cambium", "aerohive", "meraki", "enGenius", "engenius"), 30, "OUI Wi-Fi Infra"),
        MatchRule(DeviceType.ROUTER, arrayOf("mikrotik", "cisco", "juniper", "netgear", "tp-link", "asus", "d-link", "linksys", "avm", "zyxel", "fritz", "gl.inet"), 26, "OUI Router/Net"),
        MatchRule(DeviceType.FIREWALL, arrayOf("fortinet", "palo alto", "sonicwall", "sophos", "watchguard", "checkpoint"), 36, "OUI Firewall"),
        MatchRule(DeviceType.MODEM_ONT, arrayOf("arris", "technicolor", "sagemcom", "commscope", "calix", "adtran"), 30, "OUI Modem/ONT"),
        MatchRule(DeviceType.MESH_NODE, arrayOf("eero", "velop", "orbi", "deco"), 34, "OUI Mesh"),
        MatchRule(DeviceType.NAS, arrayOf("synology", "qnap", "asustor", "terramaster", "drobo", "buffalo", "western digital"), 36, "OUI NAS"),
        MatchRule(DeviceType.SERVER, arrayOf("dell", "hewlett packard enterprise", "supermicro", "ibm", "lenovo server"), 26, "OUI Server"),
        MatchRule(DeviceType.SINGLE_BOARD_COMPUTER, arrayOf("raspberry pi", "beagleboard", "hardkernel", "friendlyarm"), 38, "OUI SBC"),
        MatchRule(DeviceType.MAC_COMPUTER, arrayOf("apple"), 20, "OUI Apple"),
        MatchRule(DeviceType.WINDOWS_PC, arrayOf("microsoft", "hp inc", "lenovo", "acer", "intel corporate", "realtek"), 18, "OUI PC"),
        MatchRule(DeviceType.CHROMEBOOK, arrayOf("chromebook"), 32, "OUI Chromebook"),
        MatchRule(DeviceType.SMARTPHONE_ANDROID, arrayOf("samsung", "google", "oneplus", "xiaomi", "oppo", "vivo", "motorola", "nothing", "fairphone", "huawei"), 18, "OUI Mobile"),
        MatchRule(DeviceType.WEARABLE, arrayOf("garmin", "fitbit", "polar", "suunto", "whoop"), 34, "OUI Wearable"),
        MatchRule(DeviceType.SMART_TV, arrayOf("lg electronics", "sony visual", "hisense", "tcl", "vizio", "panasonic", "philips tv", "tp vision"), 30, "OUI Smart TV"),
        MatchRule(DeviceType.STREAMING_BOX, arrayOf("roku", "nvidia shield", "amazon technologies", "chromecast"), 28, "OUI Streaming"),
        MatchRule(DeviceType.GAME_CONSOLE, arrayOf("sony interactive", "nintendo", "xbox", "valve"), 38, "OUI Console"),
        MatchRule(DeviceType.SMART_SPEAKER, arrayOf("sonos", "bose", "harman", "bang & olufsen", "denon"), 34, "OUI Speaker"),
        MatchRule(DeviceType.MEDIA_RECEIVER, arrayOf("yamaha", "onkyo", "marantz", "pioneer"), 34, "OUI AV Receiver"),
        MatchRule(DeviceType.IP_CAMERA, arrayOf("hikvision", "dahua", "axis", "reolink", "hanwha", "vivotek", "amcrest", "foscam", "wyze", "eufy", "ezviz", "tapo"), 36, "OUI Camera"),
        MatchRule(DeviceType.SMART_DOORBELL, arrayOf("ring", "arlo", "blink"), 36, "OUI Doorbell"),
        MatchRule(DeviceType.PRINTER, arrayOf("brother", "canon", "epson", "xerox", "ricoh", "kyocera", "lexmark", "konica", "zebra", "hp printing"), 34, "OUI Printer"),
        MatchRule(DeviceType.SCANNER, arrayOf("fujitsu", "scansnap", "plustek"), 30, "OUI Scanner"),
        MatchRule(DeviceType.VOIP_PHONE, arrayOf("yealink", "polycom", "grandstream", "snom", "fanvil", "mitel", "avaya"), 38, "OUI VoIP"),
        MatchRule(DeviceType.CONFERENCE_SYSTEM, arrayOf("barco", "crestron", "extron", "biamp", "poly"), 34, "OUI Conference"),
        MatchRule(DeviceType.SMART_THERMOSTAT, arrayOf("nest", "ecobee", "honeywell", "tado", "netatmo"), 36, "OUI Thermostat"),
        MatchRule(DeviceType.SMART_PLUG, arrayOf("espressif", "shelly", "allterco", "tuya", "meross", "eve systems"), 28, "OUI Smart Plug"),
        MatchRule(DeviceType.SMART_LIGHT, arrayOf("signify", "philips hue", "lifx", "nanoleaf", "govee", "yeelight", "wiz"), 36, "OUI Smart Light"),
        MatchRule(DeviceType.ROBOT_VACUUM, arrayOf("irobot", "roborock", "ecovacs", "dreame", "sharkninja"), 38, "OUI Vacuum"),
        MatchRule(DeviceType.SMART_HUB, arrayOf("smartthings", "aqara", "lutron", "hubitat", "fibaro", "somfy", "nabu casa"), 36, "OUI Smart Hub"),
        MatchRule(DeviceType.SMART_LOCK, arrayOf("august", "yale", "nuki", "schlage", "kwikset"), 38, "OUI Smart Lock"),
        MatchRule(DeviceType.SMART_APPLIANCE, arrayOf("bosch", "siemens home", "miele", "whirlpool", "electrolux", "dyson", "daikin"), 32, "OUI Appliance"),
        MatchRule(DeviceType.WEATHER_SENSOR, arrayOf("davis", "ambient weather", "ruuvi", "qingping"), 34, "OUI Weather"),
        MatchRule(DeviceType.UPS_PDU, arrayOf("apc", "schneider electric", "eaton", "cyberpower", "tripp lite", "raritan"), 34, "OUI UPS/PDU"),
        MatchRule(DeviceType.SOLAR_INVERTER, arrayOf("fronius", "sma solar", "solaredge", "enphase", "growatt", "victron"), 38, "OUI Solar"),
        MatchRule(DeviceType.EV_CHARGER, arrayOf("wallbox", "chargepoint", "zaptec", "alpitronic", "myenergi", "keba"), 38, "OUI EV Charger"),
        MatchRule(DeviceType.INDUSTRIAL_PLC, arrayOf("siemens ag", "rockwell", "beckhoff", "wago", "phoenix contact", "moxa", "advantech", "abb"), 36, "OUI PLC"),
        MatchRule(DeviceType.POS_TERMINAL, arrayOf("ingenico", "verifone", "adyen", "square", "pax"), 38, "OUI POS"),
        MatchRule(DeviceType.MEDICAL_OR_LAB, arrayOf("medtronic", "ge healthcare", "drager", "becton", "mindray"), 38, "OUI Medical")
    )

    private val HOSTNAME_RULES = arrayOf(
        MatchRule(DeviceType.WINDOWS_PC, arrayOf("desktop-", "laptop-", "win-", "pc-", "workstation"), 28, "Host Windows", "Windows"),
        MatchRule(DeviceType.MAC_COMPUTER, arrayOf("macbook", "imac", "macmini", "mac-pro", "macstudio"), 34, "Host Mac", "macOS"),
        MatchRule(DeviceType.SMARTPHONE_IOS, arrayOf("iphone"), 34, "Host iPhone", "iOS"),
        MatchRule(DeviceType.TABLET, arrayOf("ipad", "galaxy-tab", "tablet"), 32, "Host Tablet"),
        MatchRule(DeviceType.SMARTPHONE_ANDROID, arrayOf("galaxy-", "pixel-", "android-", "oneplus", "redmi"), 28, "Host Android", "Android"),
        MatchRule(DeviceType.CHROMEBOOK, arrayOf("chromebook", "chromeos"), 34, "Host Chromebook", "ChromeOS"),
        MatchRule(DeviceType.SINGLE_BOARD_COMPUTER, arrayOf("raspberrypi", "rpi-", "orangepi", "odroid"), 34, "Host SBC", "Linux ARM"),
        MatchRule(DeviceType.HYPERVISOR, arrayOf("proxmox", "pve", "esxi", "xcp-ng"), 34, "Host Hypervisor"),
        MatchRule(DeviceType.NAS, arrayOf("synology", "diskstation", "qnap", "truenas", "freenas", "nas"), 32, "Host NAS"),
        MatchRule(DeviceType.SERVER, arrayOf("srv-", "server", "docker", "k8s", "ubuntu-srv", "debian"), 24, "Host Server"),
        MatchRule(DeviceType.ROUTER, arrayOf("router", "gateway", "gw-", "mikrotik", "fritz", "openwrt", "edgerouter", "udm"), 30, "Host Router"),
        MatchRule(DeviceType.SWITCH, arrayOf("usw", "switch", "sw-"), 28, "Host Switch"),
        MatchRule(DeviceType.ACCESS_POINT, arrayOf("uap", "unifi", "ap-", "eap", "aruba"), 30, "Host AP"),
        MatchRule(DeviceType.MESH_NODE, arrayOf("eero", "deco", "orbi", "mesh"), 30, "Host Mesh"),
        MatchRule(DeviceType.SMART_TV, arrayOf("samsungtv", "webos", "bravia", "smarttv", "lg-tv"), 30, "Host Smart TV"),
        MatchRule(DeviceType.STREAMING_BOX, arrayOf("apple-tv", "appletv", "roku", "chromecast", "shield", "firetv"), 30, "Host Streaming"),
        MatchRule(DeviceType.GAME_CONSOLE, arrayOf("ps5", "ps4", "playstation", "xbox", "nintendo", "switch-console", "steamdeck"), 34, "Host Console"),
        MatchRule(DeviceType.SMART_SPEAKER, arrayOf("sonos", "homepod", "echo-", "nest-mini", "nest-audio"), 32, "Host Speaker"),
        MatchRule(DeviceType.IP_CAMERA, arrayOf("hikvision", "dahua", "reolink", "ipcam", "cam-", "camera"), 30, "Host Camera"),
        MatchRule(DeviceType.NVR_DVR, arrayOf("nvr", "dvr"), 30, "Host NVR"),
        MatchRule(DeviceType.SMART_DOORBELL, arrayOf("doorbell", "ring-", "arlo"), 32, "Host Doorbell"),
        MatchRule(DeviceType.PRINTER, arrayOf("printer", "laserjet", "officejet", "brother", "epson", "canon", "brn", "npi"), 30, "Host Printer"),
        MatchRule(DeviceType.VOIP_PHONE, arrayOf("yealink", "polycom", "grandstream", "snom", "voip", "sip-"), 30, "Host VoIP"),
        MatchRule(DeviceType.SMART_THERMOSTAT, arrayOf("thermostat", "nest-tstat", "ecobee", "tado"), 32, "Host Thermostat"),
        MatchRule(DeviceType.SMART_PLUG, arrayOf("shelly", "tasmota", "kasa", "tapo", "plug-", "esp-"), 28, "Host Smart Plug"),
        MatchRule(DeviceType.SMART_LIGHT, arrayOf("hue-", "lifx", "nanoleaf", "wiz-", "govee", "bulb"), 30, "Host Smart Light"),
        MatchRule(DeviceType.ROBOT_VACUUM, arrayOf("roborock", "roomba", "ecovacs", "dreame", "vacuum"), 34, "Host Vacuum"),
        MatchRule(DeviceType.SMART_HUB, arrayOf("homeassistant", "hass", "smartthings", "aqara", "lutron", "hue-bridge"), 32, "Host Smart Hub"),
        MatchRule(DeviceType.SMART_LOCK, arrayOf("nuki", "yale", "smartlock", "august"), 34, "Host Smart Lock"),
        MatchRule(DeviceType.UPS_PDU, arrayOf("ups-", "apc-", "eaton", "pdu-"), 32, "Host UPS/PDU"),
        MatchRule(DeviceType.SOLAR_INVERTER, arrayOf("fronius", "solaredge", "enphase", "inverter", "sma-"), 34, "Host Solar"),
        MatchRule(DeviceType.EV_CHARGER, arrayOf("wallbox", "evse", "charger", "zaptec"), 34, "Host EV Charger"),
        MatchRule(DeviceType.INDUSTRIAL_PLC, arrayOf("plc", "s7-", "simatic", "modbus", "scada"), 34, "Host PLC"),
        MatchRule(DeviceType.POS_TERMINAL, arrayOf("pos-", "kiosk", "terminal"), 30, "Host POS")
    )

    fun classify(host: DiscoveredLanHost): DeviceClassificationResult =
        classify(DeviceClassificationInput.fromDiscoveredHost(host))

    fun classify(input: DeviceClassificationInput): DeviceClassificationResult {
        val scores = HashMap<DeviceType, Int>()
        val sourceHits = HashMap<DeviceType, MutableSet<EvidenceSource>>()
        val tags = ArrayList<EvidenceTag>()
        var osHint = ""

        fun addHit(type: DeviceType, source: EvidenceSource, detail: String, weight: Int, hint: String = "") {
            scores[type] = (scores[type] ?: 0) + weight
            sourceHits.getOrPut(type) { LinkedHashSet() }.add(source)
            tags.add(EvidenceTag(source, detail, weight))
            if (hint.isNotEmpty() && osHint.isEmpty()) osHint = hint
        }

        val snmpText = sanitize(input.snmpSysDescr + " " + input.snmpSysName).lowercase()
        if (snmpText.isNotEmpty()) {
            applyRules(snmpText, SNMP_RULES, EvidenceSource.SNMP_SYSDESCR, ::addHit)
        }

        val bannerJoined = buildString {
            for ((port, banner) in input.banners) {
                val clean = sanitize(banner)
                if (clean.isNotEmpty()) {
                    append(clean.lowercase()).append(' ')
                    val src = if (port == 22) EvidenceSource.SSH_BANNER else EvidenceSource.HTTP_BANNER
                    applyRules(clean.lowercase(), BANNER_RULES, src, ::addHit)
                }
            }
        }
        if (bannerJoined.isNotEmpty() && osHint.isEmpty()) {
            if ("windows" in bannerJoined) osHint = "Windows"
            else if ("darwin" in bannerJoined || "macos" in bannerJoined) osHint = "macOS"
            else if ("linux" in bannerJoined) osHint = "Linux"
        }

        val mdnsText = sanitize(input.mdnsServices.joinToString(" ")).lowercase()
        if (mdnsText.isNotEmpty()) {
            applyRules(mdnsText, MDNS_UPNP_RULES, EvidenceSource.MDNS, ::addHit)
        }
        val upnpText = sanitize(input.upnpInfo.joinToString(" ")).lowercase()
        if (upnpText.isNotEmpty()) {
            applyRules(upnpText, MDNS_UPNP_RULES, EvidenceSource.UPNP, ::addHit)
        }

        if (input.openPorts.isNotEmpty()) {
            for (rule in PORT_RULES) {
                val matchedPort = rule.ports.firstOrNull { it in input.openPorts }
                if (matchedPort != null) {
                    addHit(rule.type, EvidenceSource.OPEN_PORT, "${rule.label} ($matchedPort)", rule.weight, rule.osHint)
                }
            }
        }

        val vendorText = sanitize(input.vendor).lowercase()
        if (vendorText.isNotEmpty()) {
            applyRules(vendorText, OUI_RULES, EvidenceSource.OUI, ::addHit)
        }

        val netbiosText = sanitize(input.netbiosName).lowercase()
        if (netbiosText.isNotEmpty()) {
            applyRules(netbiosText, HOSTNAME_RULES, EvidenceSource.NETBIOS, ::addHit)
            if (netbiosText.startsWith("desktop-") || netbiosText.startsWith("laptop-") || netbiosText.startsWith("win-")) {
                addHit(DeviceType.WINDOWS_PC, EvidenceSource.NETBIOS, "NetBIOS Windows pattern", 20, "Windows")
            }
        }

        val hostText = sanitize(input.hostname).lowercase()
        if (hostText.isNotEmpty()) {
            applyRules(hostText, HOSTNAME_RULES, EvidenceSource.HOSTNAME, ::addHit)
        }

        val tagText = sanitize(input.serviceTags.joinToString(" ")).lowercase()
        if ("ubnt" in tagText) {
            if ("uap" in tagText || "u6" in tagText || "u7" in tagText) {
                addHit(DeviceType.ACCESS_POINT, EvidenceSource.UBNT_DISCOVERY, "UBNT AP model", 52, "UniFi OS")
            } else if ("usw" in tagText || "edgeswitch" in tagText) {
                addHit(DeviceType.SWITCH, EvidenceSource.UBNT_DISCOVERY, "UBNT Switch model", 52, "UniFi OS")
            } else if ("udm" in tagText || "uxg" in tagText || "edgerouter" in tagText) {
                addHit(DeviceType.ROUTER, EvidenceSource.UBNT_DISCOVERY, "UBNT Gateway model", 52, "UniFi OS")
            } else {
                addHit(DeviceType.ACCESS_POINT, EvidenceSource.UBNT_DISCOVERY, "UBNT Discovery", 32, "UniFi OS")
            }
        }

        if (scores.isEmpty()) {
            return DeviceClassificationResult(
                primaryType = DeviceType.UNKNOWN,
                category = DeviceCategory.UNKNOWN,
                confidencePercent = 0,
                evidenceTags = emptyList(),
                secondaryCandidates = emptyList(),
                osHint = osHint
            )
        }

        val ranked = scores.entries.sortedWith(compareByDescending<Map.Entry<DeviceType, Int>> { it.value }.thenBy { it.key.ordinal })
        val top = ranked.first()
        val runnerUpScore = ranked.getOrNull(1)?.value ?: 0
        val distinctSources = sourceHits[top.key]?.size ?: 1
        val baseConf = ((top.value.toFloat() / 90f) * 80f).toInt().coerceIn(15, 85)
        val corroborationBonus = ((distinctSources - 1).coerceAtLeast(0)) * 8
        val ambiguityPenalty = if (runnerUpScore > 0 && top.value - runnerUpScore < 10) 10 else 0
        val confidence = (baseConf + corroborationBonus - ambiguityPenalty).coerceIn(10, 99)

        val secondary = ranked.drop(1).take(3).map { (type, score) ->
            val secConf = ((score.toFloat() / 90f) * 80f).toInt().coerceIn(5, confidence)
            type to secConf
        }
        val topTags = tags.sortedByDescending { it.weight }.take(MAX_TAGS)
        return DeviceClassificationResult(
            primaryType = top.key,
            category = top.key.category,
            confidencePercent = confidence,
            evidenceTags = topTags,
            secondaryCandidates = secondary,
            osHint = osHint
        )
    }

    private fun applyRules(
        haystack: String,
        rules: Array<MatchRule>,
        source: EvidenceSource,
        onMatch: (DeviceType, EvidenceSource, String, Int, String) -> Unit
    ) {
        for (rule in rules) {
            val hit = rule.keywords.firstOrNull { it in haystack } ?: continue
            onMatch(rule.type, source, "${rule.label}: $hit", rule.weight, rule.osHint)
        }
    }

    private fun sanitize(raw: String): String {
        val sb = StringBuilder(minOf(raw.length, MAX_TEXT_LEN))
        for (ch in raw) {
            if (sb.length >= MAX_TEXT_LEN) break
            sb.append(if (ch.code in 32..126) ch else ' ')
        }
        return sb.toString().trim()
    }
}
