package com.example.wiprober.engine.roaming

/** Passive 802.11r/k/v fast-roaming capability flags decoded from beacon/probe IEs. */
data class RoamingCapabilities(val dot11r: Boolean = false, val dot11k: Boolean = false, val dot11v: Boolean = false)

enum class RoamEventKind { SEAMLESS_HANDOFF, HANDOFF, LINK_DROP }

/** Geotagged roaming handoff or packet-loss drop marker. */
data class RoamDropEvent(
    val timestampMs: Long,
    val fromBssid: String,
    val toBssid: String,
    val ssid: String,
    val outageDurationMs: Long,
    val droppedPackets: Int,
    val mosAtEvent: Double,
    val rssiBeforeDbm: Int,
    val rssiAfterDbm: Int,
    val capabilities: RoamingCapabilities,
    val kind: RoamEventKind,
    val localX: Double,
    val localY: Double,
    val lat: Double? = null,
    val lon: Double? = null
)
