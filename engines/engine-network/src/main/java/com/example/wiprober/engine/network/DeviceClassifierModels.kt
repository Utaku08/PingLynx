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
data class EvidenceTag(val source: EvidenceSource, val detail: String, val weight: Int)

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
                ip = host.ip, mac = host.mac, vendor = host.vendor, hostname = host.hostname,
                openPorts = host.openPorts, banners = host.banners, mdnsServices = mdns, upnpInfo = upnp,
                snmpSysDescr = host.snmpSysDescr, snmpSysName = host.snmpSysName,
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
