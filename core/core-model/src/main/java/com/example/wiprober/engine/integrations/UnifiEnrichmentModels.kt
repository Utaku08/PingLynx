package com.example.wiprober.engine.integrations

enum class EnrichmentSource { UNIFI_API, SNMP_FALLBACK }

data class UnifiApEnrichment(
    val bssid: String,
    val apName: String,
    val apModel: String = "",
    val apMac: String = "",
    val apIp: String = "",
    val ssid: String = "",
    val switchName: String = "",
    val switchMac: String = "",
    val uplinkPort: Int? = null,
    val poeWatts: Double? = null,
    val vapClientCount: Int? = null,
    val apTotalClients: Int? = null,
    val source: EnrichmentSource = EnrichmentSource.UNIFI_API
)
